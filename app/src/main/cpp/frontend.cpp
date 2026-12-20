#include <jni.h>
#include <libretro.h>
#include <string>

extern "C" RETRO_API void retro_get_system_info(struct retro_system_info* info);

extern "C" JNIEXPORT jstring JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeCoreInfo(JNIEnv* env, jobject /* thiz */) {
    retro_system_info info{};
    retro_get_system_info(&info);
    const std::string name = info.library_name ? info.library_name : "SwanStation";
    const std::string version = info.library_version ? info.library_version : "unknown";
    const std::string result = name + " " + version;
    return env->NewStringUTF(result.c_str());
}
