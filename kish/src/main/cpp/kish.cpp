#include "natives.h"

#include <android/log.h>
#include <jni.h>
#include <string>
#include <system_error>

namespace kish
{
namespace
{

auto describe(const char* what, int errnum) -> std::string
{
    std::string message = what;
    if (errnum != 0)
    {
        message += ": " + std::generic_category().message(errnum);
    }
    return message;
}

} // namespace

void throwIllegalState(JNIEnv* env, const char* what, int errnum)
{
    jclass type = env->FindClass("java/lang/IllegalStateException");
    if (type != nullptr)
    {
        env->ThrowNew(type, describe(what, errnum).c_str());
    }
}

void logError(const char* tag, const char* what, int errnum)
{
    __android_log_write(ANDROID_LOG_ERROR, tag, describe(what, errnum).c_str());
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
