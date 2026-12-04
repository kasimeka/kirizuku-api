// The server's half: starts the client's shell in a session of its own, on a pseudo-terminal or pipes.

#include "natives.h"

#include <array>
#include <bit>
#include <cerrno>
#include <cstddef>
#include <cstdint>
#include <fcntl.h>
#include <jni.h>
#include <signal.h> // NOLINT(modernize-deprecated-headers): sigaction and sigprocmask are POSIX, not in csignal
#include <span>
#include <stdlib.h>    // NOLINT(modernize-deprecated-headers): posix_openpt and its kin are POSIX, not in cstdlib
#include <sys/ioctl.h> // IWYU pragma: keep (ioctl, and TIOCSCTTY through bionic's internal headers)
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h> // IWYU pragma: keep (winsize and the TIOC requests, through bionic's internal headers)
#include <unistd.h>
#include <memory>
#include <cstdlib>
#include <utility>

// The C runtime's; unistd.h declares it only under _GNU_SOURCE.
extern char** environ; // NOLINT(readability-redundant-declaration,cppcoreguidelines-avoid-non-const-global-variables)

namespace kish
{
namespace
{

constexpr const char* kTag = "kish";
constexpr const char* kShell = "/system/bin/sh";

// A client may pass at most this many arguments and environment variables, in at most this many bytes for each list;
// the kernel's own limit for both together is a quarter of the stack limit, 2 MiB by default.
constexpr std::size_t kMaxStrings = 4096;
constexpr std::size_t kMaxBlockBytes = 1U << 20U;

// Longer than any /dev/pts/<n>.
constexpr std::size_t kPtyPathMax = 64;

// The standard streams, in their file descriptors' order, and the tty mask's bit for each (KishProtocol.kt's Ttys).
constexpr std::size_t kStreams = 3;
constexpr std::array<unsigned, kStreams> kTtyBits{1U, 1U << 1U, 1U << 2U};
constexpr std::size_t kStdin = 0;
constexpr std::size_t kStderr = 2;

// What the child exits with when it cannot become the shell, as a shell does for a command it cannot run.
constexpr int kExecFailed = 127;
constexpr int kSignalBase = 128;

// The values spawn returns: the pid, then the server's ends.
enum class End : std::uint8_t
{
    Pid,
    Stdin,
    Stdout,
    Stderr,
    Terminal,
    Count,
};

// A file descriptor, closed with its owner unless released.
class Fd
{
  public:
    Fd() = default;
    explicit Fd(int fd) : fd_(fd)
    {
    }
    Fd(const Fd&) = delete;
    auto operator=(const Fd&) -> Fd& = delete;
    Fd(Fd&& other) noexcept : fd_(std::exchange(other.fd_, -1))
    {
    }
    auto operator=(Fd&& other) noexcept -> Fd&
    {
        reset(std::exchange(other.fd_, -1));
        return *this;
    }
    ~Fd()
    {
        reset(-1);
    }

    [[nodiscard]] auto get() const -> int
    {
        return fd_;
    }
    [[nodiscard]] auto valid() const -> bool
    {
        return fd_ >= 0;
    }
    auto release() -> int
    {
        return std::exchange(fd_, -1);
    }
    void reset(int fd)
    {
        if (fd_ >= 0)
        {
            close(fd_);
        }
        fd_ = fd;
    }

  private:
    int fd_ = -1;
};

// The bytes of a Java byte array, which are NUL-terminated strings (KishProtocol.kt's nulTerminated).
struct Block
{
    struct Free
    {
        void operator()(char* block) const
        {
            std::free(block); // NOLINT(cppcoreguidelines-no-malloc,cppcoreguidelines-owning-memory): see readBlock
        }
    };

    std::unique_ptr<char, Free> bytes;
    std::size_t size = 0;

    [[nodiscard]] auto view() const -> std::span<const char>
    {
        return {bytes.get(), size};
    }
};

// Copies array into block; false, with an exception pending, when it is too long or cannot be held.
auto readBlock(JNIEnv* env, jbyteArray array, Block& block) -> bool
{
    const jsize length = env->GetArrayLength(array);
    if (length < 0 || std::cmp_greater(length, kMaxBlockBytes))
    {
        throwIllegalState(env, "too many bytes of arguments or environment", 0);
        return false;
    }
    block.size = static_cast<std::size_t>(length);
    // malloc, whose failure is a null: operator new's is an exception, which this library is built without.
    block.bytes.reset(static_cast<char*>(
        std::malloc(block.size + 1))); // NOLINT(cppcoreguidelines-no-malloc,cppcoreguidelines-owning-memory)
    if (!block.bytes)
    {
        throwIllegalState(env, "out of memory", 0);
        return false;
    }
    // NOLINTNEXTLINE(cppcoreguidelines-pro-type-reinterpret-cast): jbyte is signed char, the same bytes as char
    env->GetByteArrayRegion(array, 0, length, reinterpret_cast<jbyte*>(block.bytes.get()));
    return true;
}

// Points out at each string of block, then a null; false when block is not NUL-terminated strings that fit out.
auto splitStrings(std::span<const char> block, std::span<const char*> out) -> bool
{
    if (!block.empty() && block.back() != '\0')
    {
        return false;
    }
    std::size_t found = 0;
    std::size_t start = 0;
    for (std::size_t i = 0; i < block.size(); ++i)
    {
        if (block[i] != '\0')
        {
            continue;
        }
        if (found + 1 >= out.size())
        {
            return false;
        }
        out[found++] = &block[start];
        start = i + 1;
    }
    out[found] = nullptr;
    return true;
}

// What the shell runs with: argv and envp point into the blocks, which outlive the fork.
struct Command
{
    Block args;
    Block environment;
    Block dir;
    std::array<const char*, kMaxStrings + 2> argv{};
    std::array<const char*, kMaxStrings + 1> envv{};
    const char* const* envp = nullptr;
};

// Fills command from the client's blocks; false, with an exception pending, when one is malformed.
auto readCommand(JNIEnv* env, jbyteArray argBlock, jbyteArray envBlock, jbyteArray dirBlock, Command& command) -> bool
{
    command.argv[0] = kShell;
    if (!readBlock(env, argBlock, command.args))
    {
        return false;
    }
    if (!splitStrings(command.args.view(), std::span(command.argv).subspan(1)))
    {
        throwIllegalState(env, "malformed arguments", 0);
        return false;
    }
    command.envp = environ;
    if (envBlock != nullptr)
    {
        if (!readBlock(env, envBlock, command.environment))
        {
            return false;
        }
        if (!splitStrings(command.environment.view(), command.envv))
        {
            throwIllegalState(env, "malformed environment", 0);
            return false;
        }
        command.envp = command.envv.data();
    }
    if (!readBlock(env, dirBlock, command.dir))
    {
        return false;
    }
    if (command.dir.size == 0 || command.dir.view().back() != '\0')
    {
        throwIllegalState(env, "malformed directory", 0);
        return false;
    }
    return true;
}

// Each stream's two ends: on the terminal, its controller's copy for the server and the terminal's path for the
// shell; on a pipe, one end each.
struct Streams
{
    std::array<bool, kStreams> onTty{};
    Fd controller;
    std::array<char, kPtyPathMax> ptyPath{};
    std::array<Fd, kStreams> serverEnds;
    std::array<Fd, kStreams> shellEnds;
};

// Opens the terminal and the pipes the mask asks for; false, with an exception pending, when it cannot.
auto openStreams(JNIEnv* env, unsigned ttyMask, Streams& streams) -> bool
{
    for (std::size_t i = 0; i < kStreams; ++i)
    {
        streams.onTty.at(i) = (ttyMask & kTtyBits.at(i)) != 0;
    }
    if (streams.onTty[0] || streams.onTty[1] || streams.onTty[2])
    {
        streams.controller = Fd(posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC));
        const int controller = streams.controller.get();
        if (!streams.controller.valid() || grantpt(controller) != 0 || unlockpt(controller) != 0 ||
            ptsname_r(controller, streams.ptyPath.data(), streams.ptyPath.size()) != 0)
        {
            throwIllegalState(env, "unable to open a pseudo-terminal", errno);
            return false;
        }
    }
    for (std::size_t i = 0; i < kStreams; ++i)
    {
        if (streams.onTty.at(i))
        {
            // stderr on the terminal reaches the client through stdout's copy.
            const bool copy = i != kStderr;
            streams.serverEnds.at(i) = Fd(copy ? fcntl(streams.controller.get(), F_DUPFD_CLOEXEC, 0) : -1);
            if (copy && !streams.serverEnds.at(i).valid())
            {
                throwIllegalState(env, "unable to copy the terminal", errno);
                return false;
            }
            continue;
        }
        std::array<int, 2> pipe{-1, -1};
        if (pipe2(pipe.data(), O_CLOEXEC) != 0)
        {
            throwIllegalState(env, "unable to make a pipe", errno);
            return false;
        }
        // The shell reads its stdin and writes the others.
        const bool shellReads = i == kStdin;
        streams.shellEnds.at(i) = Fd(pipe.at(shellReads ? 0 : 1));
        streams.serverEnds.at(i) = Fd(pipe.at(shellReads ? 1 : 0));
    }
    return true;
}

// In the forked child, before exec: only async-signal-safe calls, since the server's other threads may hold any lock
// at the fork, and nothing is allocated or logged.
[[noreturn]] void becomeShell(const Command& command, const Streams& streams)
{
    sigset_t none;
    sigemptyset(&none);
    sigprocmask(SIG_SETMASK, &none, nullptr);
    struct sigaction defaultAction = {};
    defaultAction.sa_handler = SIG_DFL; // NOLINT(cppcoreguidelines-pro-type-union-access): POSIX's own layout
    sigaction(SIGPIPE, &defaultAction, nullptr);

    setsid();
    int terminal = -1;
    if (streams.controller.valid())
    {
        terminal = open(streams.ptyPath.data(), O_RDWR); // NOLINT(cppcoreguidelines-pro-type-vararg): open's mode
        if (terminal < 0)
        {
            _exit(kExecFailed);
        }
        ioctl(terminal, TIOCSCTTY, 0); // NOLINT(cppcoreguidelines-pro-type-vararg): ioctl's C signature
    }
    for (std::size_t i = 0; i < kStreams; ++i)
    {
        const int source = streams.onTty[i] ? terminal : streams.shellEnds[i].get();
        if (source < 0 || dup2(source, static_cast<int>(i)) < 0)
        {
            _exit(kExecFailed);
        }
    }
    if (terminal > STDERR_FILENO)
    {
        close(terminal);
    }
    chdir(command.dir.bytes
              .get()); // KishService checked that it can; a race that removed it leaves the shell where it is
    // NOLINTNEXTLINE(cppcoreguidelines-pro-type-const-cast): execve's C signature, which does not write to them
    execve(kShell, const_cast<char* const*>(command.argv.data()), const_cast<char* const*>(command.envp));
    _exit(kExecFailed);
}

auto spawn(JNIEnv* env, jclass /*type*/, jbyteArray argBlock, jbyteArray envBlock, jbyteArray dirBlock, jbyte ttyMask)
    -> jintArray
{
    Command command;
    Streams streams;
    if (!readCommand(env, argBlock, envBlock, dirBlock, command) ||
        !openStreams(env, static_cast<unsigned>(static_cast<unsigned char>(ttyMask)), streams))
    {
        return nullptr;
    }

    const pid_t pid = fork();
    if (pid < 0)
    {
        throwIllegalState(env, "unable to fork", errno);
        return nullptr;
    }
    if (pid == 0)
    {
        becomeShell(command, streams);
    }

    std::array<jint, static_cast<std::size_t>(End::Count)> ends{};
    jintArray result = env->NewIntArray(static_cast<jsize>(ends.size()));
    if (result == nullptr)
    {
        // The JVM is out of memory and the client will not hear of this shell: it goes before anyone can use it.
        kill(pid, SIGKILL);
        while (waitpid(pid, nullptr, 0) < 0 && errno == EINTR)
        {
        }
        return nullptr;
    }
    ends[static_cast<std::size_t>(End::Pid)] = pid;
    for (std::size_t i = 0; i < kStreams; ++i)
    {
        ends.at(static_cast<std::size_t>(End::Stdin) + i) = streams.serverEnds.at(i).release();
    }
    ends[static_cast<std::size_t>(End::Terminal)] = streams.controller.release();
    env->SetIntArrayRegion(result, 0, static_cast<jsize>(ends.size()), ends.data());
    return result;
}

// NOLINTNEXTLINE(bugprone-easily-swappable-parameters): the JNI signature HostNative declares
void setWindowSize(JNIEnv* /*env*/, jclass /*type*/, jint terminal, jlong size)
{
    static_assert(sizeof(winsize) == sizeof(jlong));
    const auto window = std::bit_cast<winsize>(size);
    if (ioctl(terminal, TIOCSWINSZ, &window) != 0) // NOLINT(cppcoreguidelines-pro-type-vararg): ioctl's C signature
    {
        logError(kTag, "TIOCSWINSZ", errno);
    }
}

auto awaitExit(JNIEnv* env, jclass /*type*/, jint pid) -> jint
{
    siginfo_t info{};
    while (waitid(P_PID, static_cast<id_t>(pid), &info, WEXITED | WNOWAIT) != 0)
    {
        if (errno != EINTR)
        {
            throwIllegalState(env, "waitid", errno);
            return 0;
        }
    }
    // NOLINTBEGIN(cppcoreguidelines-pro-type-union-access): siginfo_t is POSIX's own layout
    return info.si_code == CLD_EXITED ? info.si_status : kSignalBase + info.si_status;
    // NOLINTEND(cppcoreguidelines-pro-type-union-access)
}

void reap(JNIEnv* /*env*/, jclass /*type*/, jint pid)
{
    while (waitpid(pid, nullptr, 0) < 0 && errno == EINTR)
    {
    }
}

} // namespace

auto registerHostNatives(JNIEnv* env) -> bool
{
    jclass type = env->FindClass("kirizuku/kish/HostNative");
    if (type == nullptr)
    {
        return false;
    }
    // NOLINTBEGIN(cppcoreguidelines-pro-type-reinterpret-cast): JNI's registration table is untyped
    const std::array methods{
        JNINativeMethod{"spawn", "([B[B[BB)[I", reinterpret_cast<void*>(spawn)},
        JNINativeMethod{"setWindowSize", "(IJ)V", reinterpret_cast<void*>(setWindowSize)},
        JNINativeMethod{"awaitExit", "(I)I", reinterpret_cast<void*>(awaitExit)},
        JNINativeMethod{"reap", "(I)V", reinterpret_cast<void*>(reap)},
    };
    // NOLINTEND(cppcoreguidelines-pro-type-reinterpret-cast)
    return env->RegisterNatives(type, methods.data(), static_cast<jint>(methods.size())) == JNI_OK;
}

} // namespace kish
