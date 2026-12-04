// The client's half: the local terminal's raw mode and window size.

#include "natives.h"

#include <array>
#include <bit>
#include <cerrno>
#include <cstddef>
#include <fcntl.h> // IWYU pragma: keep (O_* and F_* through bionic's internal headers)
#include <jni.h>
#include <mutex>
#include <optional>
#include <signal.h>    // NOLINT(modernize-deprecated-headers): sigaction is POSIX, not in csignal
#include <sys/ioctl.h> // IWYU pragma: keep (ioctl, and TIOCGWINSZ through bionic's internal headers)
#include <sys/types.h>
#include <termios.h> // IWYU pragma: keep (termios, through bionic's internal headers)
#include <unistd.h>

namespace kish
{
namespace
{

constexpr const char* kTag = "kish";

// Window changes read at once; any number of them is one change, since the size is read afresh after.
constexpr std::size_t kChangesBatch = 64;

// NOLINTBEGIN(cppcoreguidelines-avoid-non-const-global-variables): the process has one terminal, kish's, and a signal
// handler reaches only globals
// The terminal's settings before makeRaw, for restore.
std::mutex savedMutex;
std::optional<termios> saved;

// SIGWINCH reaches awaitWindowChange through a pipe: the handler only writes to it, which is async-signal-safe.
std::array<int, 2> windowChanges{-1, -1};
// NOLINTEND(cppcoreguidelines-avoid-non-const-global-variables)

void onWindowChange(int /*signal*/)
{
    const int savedErrno = errno;
    const char byte = 0;
    [[maybe_unused]] const ssize_t written = write(windowChanges[1], &byte, 1); // a full pipe already says it changed
    errno = savedErrno;
}

auto watchWindowChanges() -> bool
{
    // NOLINTNEXTLINE(cppcoreguidelines-pro-type-vararg): fcntl's C signature
    if (pipe2(windowChanges.data(), O_CLOEXEC) != 0 || fcntl(windowChanges[1], F_SETFL, O_NONBLOCK) != 0)
    {
        return false;
    }
    struct sigaction action = {};
    action.sa_handler = onWindowChange; // NOLINT(cppcoreguidelines-pro-type-union-access): POSIX's own layout
    action.sa_flags = SA_RESTART;
    sigemptyset(&action.sa_mask);
    return sigaction(SIGWINCH, &action, nullptr) == 0;
}

auto makeRaw(JNIEnv* /*env*/, jclass /*type*/, jint fd) -> jboolean
{
    termios settings{};
    if (tcgetattr(fd, &settings) != 0)
    {
        return JNI_FALSE;
    }
    const std::scoped_lock lock(savedMutex);
    saved = settings;
    cfmakeraw(&settings);
    return tcsetattr(fd, TCSANOW, &settings) == 0 ? JNI_TRUE : JNI_FALSE;
}

void restore(JNIEnv* /*env*/, jclass /*type*/, jint fd)
{
    const std::scoped_lock lock(savedMutex);
    if (saved && tcsetattr(fd, TCSANOW, &*saved) != 0)
    {
        logError(kTag, "tcsetattr", errno);
    }
}

auto windowSize(JNIEnv* /*env*/, jclass /*type*/, jint fd) -> jlong
{
    static_assert(sizeof(winsize) == sizeof(jlong));
    winsize window{};
    if (ioctl(fd, TIOCGWINSZ, &window) != 0) // NOLINT(cppcoreguidelines-pro-type-vararg): ioctl's C signature
    {
        logError(kTag, "TIOCGWINSZ", errno);
    }
    return std::bit_cast<jlong>(window);
}

void startWatchingWindowChanges(JNIEnv* env, jclass /*type*/)
{
    if (!watchWindowChanges())
    {
        throwIllegalState(env, "unable to watch the window size", errno);
    }
}

void awaitWindowChange(JNIEnv* env, jclass /*type*/)
{
    std::array<char, kChangesBatch> changes{};
    while (read(windowChanges[0], changes.data(), changes.size()) < 0)
    {
        if (errno != EINTR)
        {
            throwIllegalState(env, "reading window changes", errno);
            return;
        }
    }
}

} // namespace

auto registerTerminalNatives(JNIEnv* env) -> bool
{
    jclass type = env->FindClass("kirizuku/kish/TerminalNative");
    if (type == nullptr)
    {
        return false;
    }
    // NOLINTBEGIN(cppcoreguidelines-pro-type-reinterpret-cast): JNI's registration table is untyped
    const std::array methods{
        JNINativeMethod{"makeRaw", "(I)Z", reinterpret_cast<void*>(makeRaw)},
        JNINativeMethod{"restore", "(I)V", reinterpret_cast<void*>(restore)},
        JNINativeMethod{"windowSize", "(I)J", reinterpret_cast<void*>(windowSize)},
        JNINativeMethod{"watchWindowChanges", "()V", reinterpret_cast<void*>(startWatchingWindowChanges)},
        JNINativeMethod{"awaitWindowChange", "()V", reinterpret_cast<void*>(awaitWindowChange)},
    };
    // NOLINTEND(cppcoreguidelines-pro-type-reinterpret-cast)
    return env->RegisterNatives(type, methods.data(), static_cast<jint>(methods.size())) == JNI_OK;
}

} // namespace kish
