//! `HostNative`, the server's half: starts the client's shell in a session of its own, on a pseudo-terminal or
//! pipes, and waits for it.

use core::ffi::{CStr, c_void};

use jni_sys::{jbyte, jbyteArray, jclass, jint, jintArray, jlong};
use log::Errno;

use crate::command::{Blocks, Command, MAX_BLOCK_BYTES, Strings, directory};
use crate::exit::{EXEC_FAILED, Ended};
use crate::failure::{Call, Failure, Refusal};
use crate::record::{KishEvent, Unreported, report};
use crate::streams::{Plan, STREAMS, any_terminal, plans};
use crate::sys::{self, Env, Fd, Forked, Locked, Native, Natives, Pid, PseudoTerminal};
use crate::window::Window;

#[expect(unsafe_code, reason = "the slice's own registration table, where each function meets its JNI signature")]
pub const NATIVES: Natives = Natives {
    class: c"kirizuku/kish/HostNative",
    // SAFETY: each function below takes and returns what its signature names, after the env and the class.
    methods: unsafe {
        &[
            Native::new(c"spawn", c"([B[B[BB)[I", spawn as *const c_void),
            Native::new(c"setWindowSize", c"(IJ)V", set_window_size as *const c_void),
            Native::new(c"awaitExit", c"(I)I", await_exit as *const c_void),
            Native::new(c"reap", c"(I)V", reap as *const c_void),
        ]
    },
};

const SHELL: &CStr = c"/system/bin/sh";

/// The client's blocks, copied in one spawn at a time: too large for a binder thread's stack, and there is no heap.
static BLOCKS: Locked<Blocks> = Locked::new(Blocks {
    arguments: [0; MAX_BLOCK_BYTES],
    environment: [0; MAX_BLOCK_BYTES],
    directory: [0; MAX_BLOCK_BYTES],
});

/// One stream's ends, as opened for its plan.
enum End {
    /// On the terminal; the server's copy of the controller, except for stderr.
    Terminal(Option<Fd>),
    Pipe {
        server: Fd,
        shell: Fd,
    },
}

impl End {
    fn into_server(self) -> Option<Fd> {
        match self {
            Self::Terminal(copy) => copy,
            Self::Pipe { server, .. } => Some(server),
        }
    }
}

struct Streams {
    terminal: Option<PseudoTerminal>,
    ends: [End; STREAMS],
}

/// A started shell, and the server's ends of its streams and terminal.
struct Shell {
    pid: Pid,
    ends: [Option<Fd>; STREAMS],
    terminal: Option<Fd>,
}

extern "system" fn spawn(
    env: Env,
    _class: jclass,
    arguments: jbyteArray,
    environment: jbyteArray,
    directory: jbyteArray,
    ttys: jbyte,
) -> jintArray {
    let started = BLOCKS.with(|blocks| {
        let command = read_command(&env, blocks, arguments, environment, directory)?;
        let streams = open_streams(plans(ttys.cast_unsigned()))?;
        start(&command, streams)
    });
    match started {
        Ok(shell) => hand_over(&env, shell),
        Err(failure) => {
            env.throw(failure);
            core::ptr::null_mut()
        }
    }
}

fn read_command<'a>(
    env: &Env,
    blocks: &'a mut Blocks,
    arguments: jbyteArray,
    environment: jbyteArray,
    directory_block: jbyteArray,
) -> Result<Command<'a>, Failure> {
    let arguments =
        Strings::parse(env.copy_block(arguments, &mut blocks.arguments)?).ok_or(Refusal::MalformedArguments)?;
    let environment = if environment.is_null() {
        None
    } else {
        let block = env.copy_block(environment, &mut blocks.environment)?;
        Some(Strings::parse(block).ok_or(Refusal::MalformedEnvironment)?)
    };
    let directory =
        directory(env.copy_block(directory_block, &mut blocks.directory)?).ok_or(Refusal::MalformedDirectory)?;
    Ok(Command { arguments, environment, directory })
}

fn open_streams(plans: [Plan; STREAMS]) -> Result<Streams, Failure> {
    let terminal = if any_terminal(plans) {
        Some(sys::open_pseudo_terminal().map_err(|errno| Failure::Failed(Call::OpenPseudoTerminal, errno))?)
    } else {
        None
    };
    let open = |plan| -> Result<End, Failure> {
        let pipe = || sys::pipe().map_err(|errno| Failure::Failed(Call::MakePipe, errno));
        Ok(match plan {
            Plan::Terminal => {
                let controller = &terminal.as_ref().expect("a plan on the terminal opened one").controller;
                End::Terminal(Some(controller.duplicate().map_err(|errno| Failure::Failed(Call::CopyTerminal, errno))?))
            }
            Plan::TerminalShared => End::Terminal(None),
            Plan::PipeIn => {
                let (read, write) = pipe()?;
                End::Pipe { server: write, shell: read }
            }
            Plan::PipeOut => {
                let (read, write) = pipe()?;
                End::Pipe { server: read, shell: write }
            }
        })
    };
    let [stdin, stdout, stderr] = plans;
    let ends = [open(stdin)?, open(stdout)?, open(stderr)?];
    Ok(Streams { terminal, ends })
}

fn start(command: &Command<'_>, streams: Streams) -> Result<Shell, Failure> {
    match sys::fork().map_err(|errno| Failure::Failed(Call::Fork, errno))? {
        Forked::Child => become_shell(command, &streams),
        Forked::Parent(pid) => {
            let Streams { terminal, ends } = streams;
            Ok(Shell { pid, ends: ends.map(End::into_server), terminal: terminal.map(|terminal| terminal.controller) })
        }
    }
}

/// In the forked child: only async-signal-safe calls, and nothing logged, until it execs or exits.
fn become_shell(command: &Command<'_>, streams: &Streams) -> ! {
    sys::reset_signals();
    sys::new_session();
    let terminal = streams
        .terminal
        .as_ref()
        .map(|terminal| sys::take_terminal(terminal.path()).unwrap_or_else(|_| sys::exit_child(EXEC_FAILED)));
    for (stream, end) in streams.ends.iter().enumerate() {
        let source = match end {
            End::Terminal(_) => terminal.as_ref(),
            End::Pipe { shell, .. } => Some(shell),
        };
        if source.is_none_or(|source| sys::dup_onto(source, stream).is_err()) {
            sys::exit_child(EXEC_FAILED);
        }
    }
    if let Some(terminal) = terminal {
        sys::close_unless_standard(terminal);
    }
    // KishService checked that the shell can enter it; a race that removed it leaves the shell where it is.
    sys::enter(command.directory);
    sys::execve(SHELL, command.arguments, command.environment);
    sys::exit_child(EXEC_FAILED)
}

/// The pid, then the server's ends of stdin, stdout, stderr and the terminal (KishHost.kt's `End`), -1 for an end
/// there is none of; each end is Java's to close from here.
fn hand_over(env: &Env, shell: Shell) -> jintArray {
    let Shell { pid, ends, terminal } = shell;
    let raw = |fd: &Option<Fd>| fd.as_ref().map_or(-1, Fd::raw);
    let [stdin, stdout, stderr] = &ends;
    let values = [pid.raw(), raw(stdin), raw(stdout), raw(stderr), raw(&terminal)];
    let Some(array) = env.int_array(&values) else {
        // The JVM is out of memory and the client will not hear of this shell: it goes before anyone can use it.
        sys::kill_and_reap(pid);
        return core::ptr::null_mut();
    };
    ends.into_iter().chain([terminal]).flatten().for_each(|fd| {
        fd.into_raw();
    });
    array
}

extern "system" fn set_window_size(_env: Env, _class: jclass, terminal: jint, size: jlong) {
    if let Err(errno) = sys::set_window(terminal, Window::from_packed(size)) {
        report(&KishEvent::Failed(Unreported::WindowSizeNotSet, errno));
    }
}

extern "system" fn await_exit(env: Env, _class: jclass, pid: jint) -> jint {
    // A pid that cannot be one process fails as waitid itself would fail it.
    let ended = Pid::of(pid).ok_or(Errno(libc::EINVAL)).and_then(sys::await_exit);
    ended.map_or_else(
        |errno| {
            env.throw(Failure::Failed(Call::Waitid, errno));
            0
        },
        Ended::code,
    )
}

extern "system" fn reap(_env: Env, _class: jclass, pid: jint) {
    if let Some(pid) = Pid::of(pid) {
        sys::reap(pid);
    }
}
