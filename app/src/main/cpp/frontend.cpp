#include <jni.h>
#include <libretro.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>
#include <mutex>
#include <limits>

extern "C" RETRO_API void retro_get_system_info(struct retro_system_info* info);
extern "C" RETRO_API void retro_set_environment(retro_environment_t);
extern "C" RETRO_API void retro_set_video_refresh(retro_video_refresh_t);
extern "C" RETRO_API void retro_set_audio_sample(retro_audio_sample_t);
extern "C" RETRO_API void retro_set_audio_sample_batch(retro_audio_sample_batch_t);
extern "C" RETRO_API void retro_set_input_poll(retro_input_poll_t);
extern "C" RETRO_API void retro_set_input_state(retro_input_state_t);
extern "C" RETRO_API void retro_init(void);
extern "C" RETRO_API void retro_deinit(void);
extern "C" RETRO_API bool retro_load_game(const struct retro_game_info*);
extern "C" RETRO_API void retro_unload_game(void);
extern "C" RETRO_API void retro_run(void);

namespace {
JavaVM* g_vm = nullptr;
jobject g_activity = nullptr;
jmethodID g_video_method = nullptr;
jmethodID g_audio_method = nullptr;
std::string g_system_dir, g_save_dir;
bool g_initialized = false, g_game_loaded = false;
std::vector<int16_t> g_pending_audio;
std::mutex g_core_mutex;
std::atomic_bool g_use_gpu_thread{true};
std::array<std::atomic_bool, 16> g_buttons{};
unsigned g_pixel_format = RETRO_PIXEL_FORMAT_XRGB8888;
const retro_variable k_options[] = {
    {"swanstation_GPU_Renderer", "Renderer; Software"},
    {"swanstation_GPU_UseThread", "Use GPU Thread; false"},
    {"swanstation_CDROM_ReadThread", "CD-ROM Read Thread; true"},
    {"swanstation_CDROM_ReadaheadSectors", "CD-ROM Readahead; 8"},
    {"swanstation_CPU_ExecutionMode", "CPU Execution Mode; Recompiler"},
    {"swanstation_CPU_FastmemMode", "Fastmem Mode; MMap"},
    {nullptr, nullptr}
};

JNIEnv* current_env(bool* attached = nullptr) {
    if (attached) *attached = false;
    if (!g_vm) return nullptr;
    JNIEnv* env = nullptr;
    const jint status = g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
        if (attached) *attached = true;
    } else if (status != JNI_OK) return nullptr;
    return env;
}

bool environment(unsigned command, void* data) {
    switch (command) {
        case RETRO_ENVIRONMENT_SET_PIXEL_FORMAT: {
            const auto format = *static_cast<const retro_pixel_format*>(data);
            if (format != RETRO_PIXEL_FORMAT_XRGB8888 && format != RETRO_PIXEL_FORMAT_RGB565)
                return false;
            g_pixel_format = static_cast<unsigned>(format);
            return true;
        }
        case RETRO_ENVIRONMENT_SET_VARIABLES:
            return true;
        case RETRO_ENVIRONMENT_GET_VARIABLE: {
            auto* variable = static_cast<retro_variable*>(data);
            variable->value = nullptr;
            if (std::strcmp(variable->key, "swanstation_GPU_UseThread") == 0) {
                static thread_local std::string threaded_value;
                threaded_value = g_use_gpu_thread.load(std::memory_order_relaxed) ? "true" : "false";
                variable->value = threaded_value.c_str();
                return true;
            }
            for (const auto& option : k_options) {
                if (option.key && std::strcmp(option.key, variable->key) == 0) {
                    variable->value = std::strchr(option.value, ';') + 2;
                    return true;
                }
            }
            return false;
        }
        case RETRO_ENVIRONMENT_GET_VARIABLE_UPDATE:
            *static_cast<bool*>(data) = false;
            return true;
        case RETRO_ENVIRONMENT_GET_SYSTEM_DIRECTORY:
            *static_cast<const char**>(data) = g_system_dir.c_str();
            return true;
        case RETRO_ENVIRONMENT_GET_SAVE_DIRECTORY:
            *static_cast<const char**>(data) = g_save_dir.c_str();
            return true;
        case RETRO_ENVIRONMENT_SET_SUPPORT_NO_GAME:
            return true;
        case RETRO_ENVIRONMENT_GET_INPUT_BITMASKS:
            *static_cast<bool*>(data) = true;
            return true;
        default:
            return false;
    }
}

void video_refresh(const void* data, unsigned width, unsigned height, size_t pitch) {
    if (!data || !width || !height || !g_activity || !g_video_method) return;
    bool attached = false;
    JNIEnv* env = current_env(&attached);
    if (!env) return;
    const size_t count = static_cast<size_t>(width) * height;
    std::vector<jint> pixels(count);
    const auto* source = static_cast<const uint8_t*>(data);
    for (unsigned y = 0; y < height; ++y) {
        if (g_pixel_format == RETRO_PIXEL_FORMAT_RGB565) {
            const auto* row = reinterpret_cast<const uint16_t*>(source + y * pitch);
            for (unsigned x = 0; x < width; ++x) {
                const uint16_t p = row[x];
                const uint32_t r = ((p >> 11) & 31) * 255 / 31;
                const uint32_t g = ((p >> 5) & 63) * 255 / 63;
                const uint32_t b = (p & 31) * 255 / 31;
                pixels[static_cast<size_t>(y) * width + x] = static_cast<jint>(0xFF000000u | (r << 16) | (g << 8) | b);
            }
        } else {
            const auto* row = reinterpret_cast<const uint32_t*>(source + y * pitch);
            for (unsigned x = 0; x < width; ++x) {
                // Libretro XRGB8888 has no alpha channel; Android Bitmap requires opaque alpha.
                pixels[static_cast<size_t>(y) * width + x] = static_cast<jint>(0xFF000000u | (row[x] & 0x00FFFFFFu));
            }
        }
    }
    jintArray frame = env->NewIntArray(static_cast<jsize>(count));
    if (frame) {
        env->SetIntArrayRegion(frame, 0, static_cast<jsize>(count), pixels.data());
        env->CallVoidMethod(g_activity, g_video_method, frame, static_cast<jint>(width), static_cast<jint>(height));
        env->DeleteLocalRef(frame);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}

void send_audio_to_java(const int16_t* samples, size_t sample_count) {
    if (!samples || !sample_count || !g_activity || !g_audio_method) return;
    bool attached = false;
    JNIEnv* env = current_env(&attached);
    if (!env) return;
    jshortArray audio = env->NewShortArray(static_cast<jsize>(sample_count));
    if (audio) {
        env->SetShortArrayRegion(audio, 0, static_cast<jsize>(sample_count), samples);
        env->CallVoidMethod(g_activity, g_audio_method, audio);
        env->DeleteLocalRef(audio);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_vm->DetachCurrentThread();
}

void audio_sample(int16_t left, int16_t right) {
    g_pending_audio.push_back(left);
    g_pending_audio.push_back(right);
    if (g_pending_audio.size() >= 1024) {
        send_audio_to_java(g_pending_audio.data(), g_pending_audio.size());
        g_pending_audio.clear();
    }
}

size_t audio_batch(const int16_t* samples, size_t frames) {
    if (!samples || !frames) return frames;
    if (!g_pending_audio.empty()) {
        send_audio_to_java(g_pending_audio.data(), g_pending_audio.size());
        g_pending_audio.clear();
    }
    send_audio_to_java(samples, frames * 2);
    return frames;
}

void input_poll() {}
int16_t input_state(unsigned, unsigned device, unsigned, unsigned id) {
    if (device != RETRO_DEVICE_JOYPAD) return 0;

    // SwanStation may query all pressed buttons through the Libretro bitmask API.
    // Since GET_INPUT_BITMASKS is advertised, this case must be implemented.
    if (id == RETRO_DEVICE_ID_JOYPAD_MASK) {
        uint16_t mask = 0;
        for (unsigned button = 0; button < g_buttons.size(); ++button) {
            if (g_buttons[button].load(std::memory_order_relaxed))
                mask |= static_cast<uint16_t>(1u << button);
        }
        return static_cast<int16_t>(mask);
    }

    if (id >= g_buttons.size()) return 0;
    return g_buttons[id].load(std::memory_order_relaxed) ? 1 : 0;
}
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeCoreInfo(JNIEnv* env, jobject) {
    retro_system_info info{};
    retro_get_system_info(&info);
    const std::string name = info.library_name ? info.library_name : "SwanStation";
    const std::string version = info.library_version ? info.library_version : "unknown";
    const std::string result = name + " " + version;
    return env->NewStringUTF(result.c_str());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeStart(JNIEnv* env, jobject activity,
                                                       jstring system_dir, jstring save_dir, jstring game_path) {
    if (g_game_loaded) retro_unload_game();
    if (g_initialized) retro_deinit();
    if (g_activity) env->DeleteGlobalRef(g_activity);
    env->GetJavaVM(&g_vm);
    g_activity = env->NewGlobalRef(activity);
    jclass cls = env->GetObjectClass(activity);
    g_video_method = env->GetMethodID(cls, "onNativeVideo", "([III)V");
    g_audio_method = env->GetMethodID(cls, "onNativeAudio", "([S)V");
    if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
    const char* system = env->GetStringUTFChars(system_dir, nullptr);
    const char* save = env->GetStringUTFChars(save_dir, nullptr);
    const char* game = env->GetStringUTFChars(game_path, nullptr);
    g_system_dir = system ? system : "";
    g_save_dir = save ? save : "";
    struct retro_game_info info{};
    info.path = game;
    retro_set_environment(environment);
    retro_set_video_refresh(video_refresh);
    retro_set_audio_sample(audio_sample);
    retro_set_audio_sample_batch(audio_batch);
    retro_set_input_poll(input_poll);
    retro_set_input_state(input_state);
    retro_init();
    g_initialized = true;
    const bool loaded = retro_load_game(&info);
    g_game_loaded = loaded;
    env->ReleaseStringUTFChars(system_dir, system);
    env->ReleaseStringUTFChars(save_dir, save);
    env->ReleaseStringUTFChars(game_path, game);
    return loaded ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeSetThreadedRendering(JNIEnv*, jobject, jboolean enabled) {
    g_use_gpu_thread.store(enabled == JNI_TRUE, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeSetButtonState(JNIEnv*, jobject, jint id, jboolean pressed) {
    if (id >= 0 && static_cast<size_t>(id) < g_buttons.size())
        g_buttons[static_cast<size_t>(id)].store(pressed == JNI_TRUE, std::memory_order_relaxed);
}

extern "C" JNIEXPORT void JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeRunFrame(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_core_mutex);
    if (g_game_loaded) retro_run();
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeSaveState(JNIEnv* env, jobject) {
    std::lock_guard<std::mutex> lock(g_core_mutex);
    if (!g_game_loaded) return nullptr;
    const size_t size = retro_serialize_size();
    if (size == 0 || size > static_cast<size_t>(std::numeric_limits<jsize>::max())) return nullptr;
    std::vector<uint8_t> state(size);
    if (!retro_serialize(state.data(), state.size())) return nullptr;
    jbyteArray result = env->NewByteArray(static_cast<jsize>(size));
    if (result) env->SetByteArrayRegion(result, 0, static_cast<jsize>(size),
                                        reinterpret_cast<const jbyte*>(state.data()));
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeLoadState(JNIEnv* env, jobject, jbyteArray data) {
    if (!data) return JNI_FALSE;
    std::lock_guard<std::mutex> lock(g_core_mutex);
    if (!g_game_loaded) return JNI_FALSE;
    const jsize size = env->GetArrayLength(data);
    if (size <= 0 || static_cast<size_t>(size) != retro_serialize_size()) return JNI_FALSE;
    std::vector<uint8_t> state(static_cast<size_t>(size));
    env->GetByteArrayRegion(data, 0, size, reinterpret_cast<jbyte*>(state.data()));
    if (env->ExceptionCheck()) { env->ExceptionClear(); return JNI_FALSE; }
    return retro_unserialize(state.data(), state.size()) ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_sultanmiem_pepsiman_MainActivity_nativeStop(JNIEnv* env, jobject) {
    if (g_game_loaded) { retro_unload_game(); g_game_loaded = false; }
    if (g_initialized) { retro_deinit(); g_initialized = false; }
    for (auto& button : g_buttons) button.store(false, std::memory_order_relaxed);
    if (g_activity) { env->DeleteGlobalRef(g_activity); g_activity = nullptr; }
    g_video_method = nullptr;
    g_audio_method = nullptr;
}
