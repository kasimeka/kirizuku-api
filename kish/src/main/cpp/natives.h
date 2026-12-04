#pragma once

#include <jni.h>

namespace kish
{

// Each registers its class's natives (kirizuku.kish.HostNative, kirizuku.kish.TerminalNative); false on failure.
auto registerHostNatives(JNIEnv* env) -> bool;
auto registerTerminalNatives(JNIEnv* env) -> bool;

// Throws java.lang.IllegalStateException with what, and errno's description when errnum is not 0.
void throwIllegalState(JNIEnv* env, const char* what, int errnum);

// Logs what failed and errno's description as an error.
void logError(const char* tag, const char* what, int errnum);

} // namespace kish
