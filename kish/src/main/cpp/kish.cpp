#include "natives.h"

#include <android/log.h>
#include <jni.h>
#include <algorithm>
#include <array>
#include <cstring>
#include <string_view>

namespace kish
{
namespace
{

// Room for any message kish gives with errno's description after it; a longer one is cut short.
constexpr std::size_t kMessageMax = 256;

using Message = std::array<char, kMessageMax>;

// what, then ": " and errno's description when errnum is not 0, NUL-terminated.
auto describe(std::string_view what, int errnum) -> Message
{
    Message message{};
    auto* end = message.begin();
    const auto append = [&](std::string_view part) {
        const auto room = static_cast<std::size_t>(message.end() - 1 - end);
        end = std::copy_n(part.begin(), std::min(part.size(), room), end);
    };
    append(what);
    if (errnum != 0)
    {
        append(": ");
        append(std::strerror(errnum)); // bionic's is thread-safe: it uses a buffer of each thread's own
    }
    *end = '\0';
    return message;
}

} // namespace

void throwIllegalState(JNIEnv* env, const char* what, int errnum)
{
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr)
    {
        env->ThrowNew(type, describe(what, errnum).data());
    }
}

void logError(const char* tag, const char* what, int errnum)
{
    __android_log_write(ANDROID_LOG_ERROR, tag, describe(what, errnum).data());
}

} // namespace kish

extern "C" JNIEXPORT auto JNI_OnLoad(JavaVM* vm, void* /*reserved*/) -> jint
{
    JNIEnv* env = nullptr;
    // NOLINTNEXTLINE(cppcoreguidelines-pro-type-reinterpret-cast): GetEnv's untyped out parameter
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK)
    {
        return JNI_ERR;
    }
    if (!kish::registerHostNatives(env) || !kish::registerTerminalNatives(env))
    {
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}
