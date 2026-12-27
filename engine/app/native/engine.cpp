// libcapdroid_app.so: what the Java part of the engine needs beside Android's own libraries.
#include <dlfcn.h>
#include <jni.h>

#include <cstdlib>

extern "C" {
uint8_t* cap_screen_png(int32_t width, int32_t height, size_t* size);
void cap_bytes_free(uint8_t*, size_t);
void cap_screen_draw(uint32_t* out, int32_t width, int32_t height);
uint64_t cap_screen_shown();
void cap_screen_rate(float rate);
char* cap_screen_describe();
void cap_text_free(char*);
}

namespace capdroid {
void registerSurfaces(JavaVM*, JNIEnv*);
void registerAbsent(JNIEnv*);
}

extern "C" JNIEXPORT jbyteArray Java_capdroid_engine_SurfaceFlinger_picture(JNIEnv* env, jclass, jint width, jint height) {
    size_t size = 0;
    uint8_t* png = cap_screen_png(width, height, &size);
    jbyteArray made = env->NewByteArray(static_cast<jsize>(size));
    if (made != nullptr) {
        env->SetByteArrayRegion(made, 0, static_cast<jsize>(size), reinterpret_cast<const jbyte*>(png));
    }
    cap_bytes_free(png, size);
    return made;
}

extern "C" JNIEXPORT jboolean Java_capdroid_engine_SurfaceFlinger_draw(JNIEnv* env, jclass, jobject to, jint width, jint height) {
    void* out = env->GetDirectBufferAddress(to);
    if (out == nullptr || env->GetDirectBufferCapacity(to) < jlong{width} * height * 4) {
        return JNI_FALSE;
    }
    cap_screen_draw(static_cast<uint32_t*>(out), width, height);
    return JNI_TRUE;
}

extern "C" JNIEXPORT jlong Java_capdroid_engine_SurfaceFlinger_shown(JNIEnv*, jclass) {
    return static_cast<jlong>(cap_screen_shown());
}

extern "C" JNIEXPORT void Java_capdroid_engine_SurfaceFlinger_rate(JNIEnv*, jclass, jfloat rate) {
    cap_screen_rate(rate);
}

extern "C" JNIEXPORT jstring Java_capdroid_engine_SurfaceFlinger_layers(JNIEnv* env, jclass) {
    char* text = cap_screen_describe();
    jstring made = env->NewStringUTF(text);
    cap_text_free(text);
    return made;
}

extern "C" JNIEXPORT jboolean Java_capdroid_engine_ProcessIdentity_set(JNIEnv*, jclass, jint uid, jint gid) {
    uid_t* identity = static_cast<uid_t*>(dlsym(RTLD_DEFAULT, "capdroid_identity"));
    if (identity == nullptr) {
        return JNI_FALSE;
    }
    identity[1] = gid;
    identity[0] = uid;
    return JNI_TRUE;
}

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        return JNI_ERR;
    }
    capdroid::registerSurfaces(vm, env);
    capdroid::registerAbsent(env);
    return JNI_VERSION_1_6;
}
