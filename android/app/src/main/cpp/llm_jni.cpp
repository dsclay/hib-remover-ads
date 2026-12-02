#include <jni.h>

#include <string>

#include "llm_core.h"

static std::string str(JNIEnv *env, jstring s) {
    if (!s) return "";
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string r(c ? c : "");
    if (c) env->ReleaseStringUTFChars(s, c);
    return r;
}

extern "C" {

JNIEXPORT void JNICALL Java_com_dex_adfree_ai_Llm_nativeInit(JNIEnv *env, jobject, jstring dir) {
    llm::init(str(env, dir));
}

JNIEXPORT jstring JNICALL Java_com_dex_adfree_ai_Llm_nativeLoad(JNIEnv *env, jobject, jstring path, jint nCtx) {
    return env->NewStringUTF(llm::load(str(env, path), nCtx).c_str());
}

/** cb.onPiece(String): Boolean. Returns an error message, or "" when done. */
JNIEXPORT jstring JNICALL Java_com_dex_adfree_ai_Llm_nativeGenerate(
        JNIEnv *env, jobject, jstring system, jstring user, jint maxNew, jfloat temp, jobject cb) {
    jclass cls = env->GetObjectClass(cb);
    jmethodID mid = env->GetMethodID(cls, "onPiece", "(Ljava/lang/String;)Z");
    if (!mid) return env->NewStringUTF("Internal error");
    std::string err = llm::generate(str(env, system), str(env, user), maxNew, temp, [&](const std::string &p) {
        jstring js = env->NewStringUTF(p.c_str());
        jboolean keepGoing = env->CallBooleanMethod(cb, mid, js);
        env->DeleteLocalRef(js);
        return keepGoing == JNI_TRUE && !env->ExceptionCheck();
    });
    if (env->ExceptionCheck()) env->ExceptionClear();
    return env->NewStringUTF(err.c_str());
}

JNIEXPORT void JNICALL Java_com_dex_adfree_ai_Llm_nativeCancel(JNIEnv *, jobject) { llm::cancel(); }

JNIEXPORT void JNICALL Java_com_dex_adfree_ai_Llm_nativeUnload(JNIEnv *, jobject) { llm::unload(); }

}
