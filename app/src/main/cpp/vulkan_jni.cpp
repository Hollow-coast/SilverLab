#include <cmath>
#include "vulkan_engine.h"

#include <android/bitmap.h>
#include <android/log.h>
#include <jni.h>

#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "SilverLabVK", __VA_ARGS__)

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_silverlab_film_engine_VulkanComputeBridge_nativeProbeAvailable(JNIEnv*, jobject) {
    return silverlab::VulkanEngine::instance().probe().available ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_silverlab_film_engine_VulkanComputeBridge_nativeSupportsFp16(JNIEnv*, jobject) {
    return silverlab::VulkanEngine::instance().probe().supportsFp16 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_silverlab_film_engine_VulkanComputeBridge_nativeGetSummary(JNIEnv* env, jobject) {
    const auto caps = silverlab::VulkanEngine::instance().probe();
    return env->NewStringUTF(caps.summary.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_silverlab_film_engine_VulkanComputeBridge_nativeGetDeviceName(JNIEnv* env, jobject) {
    const auto caps = silverlab::VulkanEngine::instance().probe();
    return env->NewStringUTF(caps.deviceName.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_silverlab_film_engine_VulkanComputeBridge_nativeRunUltraLab(
    JNIEnv* env,
    jobject,
    jobject linearFloatDirectBuf,
    jint width,
    jint height,
    jintArray intParams,       // [rayCount, isMono, isSlide, isNeg]
    jfloatArray floatParams,   // [expGain, pushPull, grainStr, grainScale, halStr, dirStr, vintageLens, tempShift,
                               //  gammaR,G,B,Dmax, dminR,G,B,shoulderSoft, scanGainR,G,B,contrast, scanShadR,G,B,sat,
                               //  psfHalRadius, psfTurbRadius, psfR, psfG, psfB, psfThresh] (30 floats)
    jobject outBitmap,
    jobject progressCallback   // ProgressListener { fun onProgress(fraction: Float) } or null
) {
    if (!linearFloatDirectBuf || !intParams || !floatParams || !outBitmap) return JNI_FALSE;

    const auto* linearPtr = static_cast<const float*>(env->GetDirectBufferAddress(linearFloatDirectBuf));
    const jlong linearCap = env->GetDirectBufferCapacity(linearFloatDirectBuf);
    const jlong neededBytes = static_cast<jlong>(width) * static_cast<jlong>(height) * 4LL * sizeof(float);
    if (!linearPtr || linearCap < neededBytes) {
        LOGE("Invalid linear buffer: ptr=%p cap=%lld need=%lld", linearPtr, (long long)linearCap, (long long)neededBytes);
        return JNI_FALSE;
    }

    if (env->GetArrayLength(intParams) < 4 || env->GetArrayLength(floatParams) < 30) {
        LOGE("Parameter arrays too small");
        return JNI_FALSE;
    }

    jint ip[4];
    jfloat fp[30];
    env->GetIntArrayRegion(intParams, 0, 4, ip);
    env->GetFloatArrayRegion(floatParams, 0, 30, fp);

    silverlab::UltraLabUniforms u{};
    u.width = width;
    u.height = height;
    u.tileX = 0;
    u.tileY = 0;
    u.rayCount = ip[0];
    u.isMonochrome = ip[1];
    u.isSlide = ip[2];
    u.isNegativeOutput = ip[3];

    u.exposureGain = fp[0];
    u.pushPullStops = fp[1];
    u.grainStrength = fp[2];
    u.grainScale = fp[3];
    u.halationStrength = fp[4];
    u.dirStrength = fp[5];
    u.vintageLens = fp[6];
    u.colorTempShift = fp[7];

    for (int i = 0; i < 4; ++i) u.gammaRGB[i] = fp[8 + i];
    for (int i = 0; i < 4; ++i) u.dminRGB[i] = fp[12 + i];
    for (int i = 0; i < 4; ++i) u.scannerGainRGB[i] = fp[16 + i];
    for (int i = 0; i < 4; ++i) u.scannerShadowRGB[i] = fp[20 + i];

    silverlab::HalationPsfConfig psf{};
    psf.halationRadius = fp[24];
    psf.turbidityRadius = fp[25];
    psf.redWeight = fp[26];
    psf.greenWeight = fp[27];
    psf.blueWeight = fp[28];
    psf.highlightThreshold = fp[29];

    AndroidBitmapInfo bmpInfo{};
    if (AndroidBitmap_getInfo(env, outBitmap, &bmpInfo) != ANDROID_BITMAP_RESULT_SUCCESS ||
        bmpInfo.format != ANDROID_BITMAP_FORMAT_RGBA_8888 ||
        static_cast<int>(bmpInfo.width) != width ||
        static_cast<int>(bmpInfo.height) != height) {
        LOGE("Output bitmap mismatch: %ux%u fmt=%d expected %dx%d",
             bmpInfo.width, bmpInfo.height, bmpInfo.format, width, height);
        return JNI_FALSE;
    }

    void* bmpPixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &bmpPixels) != ANDROID_BITMAP_RESULT_SUCCESS || !bmpPixels) {
        LOGE("AndroidBitmap_lockPixels failed");
        return JNI_FALSE;
    }

    jmethodID onProgMethod = nullptr;
    if (progressCallback) {
        jclass cls = env->GetObjectClass(progressCallback);
        if (cls) {
            onProgMethod = env->GetMethodID(cls, "onProgress", "(F)V");
            env->DeleteLocalRef(cls);
        }
    }

    const bool ok = silverlab::VulkanEngine::instance().runUltraLab(
        linearPtr,
        width,
        height,
        u,
        psf,
        static_cast<uint32_t*>(bmpPixels),
        [&](float frac) {
            if (progressCallback && onProgMethod) {
                env->CallVoidMethod(progressCallback, onProgMethod, static_cast<jfloat>(frac));
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
        }
    );

    AndroidBitmap_unlockPixels(env, outBitmap);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_silverlab_film_engine_VulkanComputeBridge_nativeRunFftHalation(
    JNIEnv* env,
    jobject,
    jobject rgba512DirectBuf,
    jfloat aspect,
    jfloat halRadius,
    jfloat turbRadius,
    jfloat rWeight,
    jfloat gWeight,
    jfloat bWeight
) {
    if (!rgba512DirectBuf) return JNI_FALSE;
    auto* ptr = static_cast<float*>(env->GetDirectBufferAddress(rgba512DirectBuf));
    const jlong cap = env->GetDirectBufferCapacity(rgba512DirectBuf);
    const jlong need = 512LL * 512LL * 4LL * sizeof(float);
    if (!ptr || cap < need) return JNI_FALSE;

    silverlab::HalationPsfConfig cfg{};
    cfg.halationRadius = halRadius;
    cfg.turbidityRadius = turbRadius;
    cfg.redWeight = rWeight;
    cfg.greenWeight = gWeight;
    cfg.blueWeight = bWeight;
    cfg.highlightThreshold = 0.0f;

    return silverlab::VulkanEngine::instance().runFftHalation(ptr, aspect, cfg) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_silverlab_film_engine_VulkanComputeBridge_nativeRunUltraGrainDirField(
    JNIEnv* env,
    jobject,
    jobject inHalfDirectBuf,
    jobject outHalfDirectBuf,
    jint width,
    jint height,
    jintArray intParams,     // [rayCount, isMonochrome, originY, phaseVersion]
    jfloatArray floatParams, // grid[4], model[4], optionally rms48Phase[32]
    jobject progressCallback
) {
    if (!inHalfDirectBuf || !outHalfDirectBuf || !intParams || !floatParams) return JNI_FALSE;
    const void* inPtr = env->GetDirectBufferAddress(inHalfDirectBuf);
    void* outPtr = env->GetDirectBufferAddress(outHalfDirectBuf);
    const jlong inCap = env->GetDirectBufferCapacity(inHalfDirectBuf);
    const jlong outCap = env->GetDirectBufferCapacity(outHalfDirectBuf);
    const jlong need = static_cast<jlong>(width) * static_cast<jlong>(height) * 8LL;
    if (!inPtr || !outPtr || inCap < need || outCap < need) return JNI_FALSE;
    if (env->GetArrayLength(intParams) < 3 || env->GetArrayLength(floatParams) < 8) return JNI_FALSE;

    jint ip[3];
    jfloat fp[8];
    env->GetIntArrayRegion(intParams, 0, 3, ip);
    env->GetFloatArrayRegion(floatParams, 0, 8, fp);

    silverlab::GrainDirUniforms u{};
    u.width = width;
    u.height = height;
    u.tileX = 0;
    u.tileY = 0;
    u.rayCount = ip[0];
    u.isMonochrome = ip[1];
    u.reserved[1] = ip[2];
    if (env->GetArrayLength(intParams) >= 4) {
        jint version=0;
        env->GetIntArrayRegion(intParams,3,1,&version);
        if (version != 0 && version != 1) return JNI_FALSE;
        if (version == 1) {
            if (fp[7] != -3.0f || env->GetArrayLength(floatParams) != 40) return JNI_FALSE;
            env->GetFloatArrayRegion(floatParams,8,32,u.rms48Phases);
            for (float phase : u.rms48Phases) {
                if (!std::isfinite(phase) || phase < 0.0f || phase > 6.28318530718f) return JNI_FALSE;
            }
            u.rms48PhaseVersion = 1;
        }
    }
    for (int i = 0; i < 4; ++i) {
        u.grid[i] = fp[i];
        u.model[i] = fp[4+i];
    }

    jmethodID onProgMethod = nullptr;
    if (progressCallback) {
        jclass cls = env->GetObjectClass(progressCallback);
        if (cls) {
            onProgMethod = env->GetMethodID(cls, "onProgress", "(F)V");
            env->DeleteLocalRef(cls);
        }
    }

    const bool ok = silverlab::VulkanEngine::instance().runUltraGrainDirField(
        inPtr,
        width,
        height,
        u,
        outPtr,
        [&](float frac) {
            if (progressCallback && onProgMethod) {
                env->CallVoidMethod(progressCallback, onProgMethod, static_cast<jfloat>(frac));
                if (env->ExceptionCheck()) env->ExceptionClear();
            }
        }
    );
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_silverlab_film_engine_VulkanComputeBridge_nativeShutdown(JNIEnv*, jobject) {
    silverlab::VulkanEngine::instance().shutdown();
}

} // extern "C"
