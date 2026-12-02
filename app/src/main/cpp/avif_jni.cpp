#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <avif/avif.h>
#include <pthread.h>

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#define LOG_TAG "HyperbitAVIF"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

struct AvifEncodeTask {
    avifEncoder* encoder = nullptr;
    const avifImage* image = nullptr;
    avifRWData* output = nullptr;
    avifResult result = AVIF_RESULT_UNKNOWN_ERROR;
};

void* runAvifEncodeThread(void* arg) {
    auto* task = static_cast<AvifEncodeTask*>(arg);
    if (task && task->encoder && task->image && task->output) {
        task->result = avifEncoderWrite(task->encoder, task->image, task->output);
    }
    return nullptr;
}

// Run libaom encode on a dedicated pthread with an 8 MB stack to prevent
// Android secondary-thread 1 MB stack overflow on high-resolution images.
avifResult encodeWithLargeStack(avifEncoder* encoder, const avifImage* image, avifRWData* output) {
    AvifEncodeTask task{encoder, image, output, AVIF_RESULT_UNKNOWN_ERROR};
    pthread_t thread;
    pthread_attr_t attr;
    if (pthread_attr_init(&attr) != 0) {
        return avifEncoderWrite(encoder, image, output);
    }
    pthread_attr_setstacksize(&attr, 8 * 1024 * 1024);
    int rc = pthread_create(&thread, &attr, runAvifEncodeThread, &task);
    pthread_attr_destroy(&attr);
    if (rc != 0) {
        return avifEncoderWrite(encoder, image, output);
    }
    pthread_join(thread, nullptr);
    return task.result;
}

inline uint8_t clampByte(float v) {
    if (v <= 0.0f) return 0;
    if (v >= 255.0f) return 255;
    return static_cast<uint8_t>(std::lround(v));
}

// Fast 3x3 Gaussian-based Unsharp Mask directly on RGBA8888 pixels
void applyUnsharpMaskRGBA(uint8_t* pixels, int w, int h, int stride, int strengthLevel) {
    if (strengthLevel <= 0 || w < 3 || h < 3) return;

    float amount = 0.35f;
    if (strengthLevel == 2) amount = 0.65f;
    else if (strengthLevel >= 3) amount = 1.05f;

    const size_t rowBytes = static_cast<size_t>(stride);
    const size_t totalBytes = rowBytes * static_cast<size_t>(h);
    std::vector<uint8_t> src(pixels, pixels + totalBytes);

    for (int y = 1; y < h - 1; ++y) {
        const uint8_t* r0 = src.data() + static_cast<size_t>(y - 1) * rowBytes;
        const uint8_t* r1 = src.data() + static_cast<size_t>(y) * rowBytes;
        const uint8_t* r2 = src.data() + static_cast<size_t>(y + 1) * rowBytes;
        uint8_t* dst = pixels + static_cast<size_t>(y) * rowBytes;

        for (int x = 1; x < w - 1; ++x) {
            const size_t i = static_cast<size_t>(x) * 4;
            const size_t il = static_cast<size_t>(x - 1) * 4;
            const size_t ir = static_cast<size_t>(x + 1) * 4;

            for (int c = 0; c < 3; ++c) {
                const float blur = (
                    r0[il + c] + 2.0f * r0[i + c] + r0[ir + c] +
                    2.0f * r1[il + c] + 4.0f * r1[i + c] + 2.0f * r1[ir + c] +
                    r2[il + c] + 2.0f * r2[i + c] + r2[ir + c]
                ) * (1.0f / 16.0f);

                const float orig = static_cast<float>(r1[i + c]);
                const float sharp = orig + (orig - blur) * amount;
                dst[i + c] = clampByte(sharp);
            }
            dst[i + 3] = r1[i + 3];
        }
    }
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_id_hyperbit_avif_NativeAvifBridge_getAvifVersion(JNIEnv* env, jclass) {
    std::string ver = std::string("libavif ") + avifVersion() + " (libaom-av1)";
    return env->NewStringUTF(ver.c_str());
}

JNIEXPORT void JNICALL
Java_id_hyperbit_avif_NativeAvifBridge_sharpenBitmapNative(
    JNIEnv* env,
    jclass,
    jobject bitmap,
    jint strengthLevel
) {
    if (!bitmap || strengthLevel <= 0) return;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return;
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return;

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) return;

    applyUnsharpMaskRGBA(
        static_cast<uint8_t*>(pixels),
        static_cast<int>(info.width),
        static_cast<int>(info.height),
        static_cast<int>(info.stride),
        static_cast<int>(strengthLevel)
    );

    AndroidBitmap_unlockPixels(env, bitmap);
}

JNIEXPORT jstring JNICALL
Java_id_hyperbit_avif_NativeAvifBridge_encodeBitmapToAvif(
    JNIEnv* env,
    jclass,
    jobject bitmap,
    jstring outputPath,
    jint quality,
    jint speed,
    jboolean lossless,
    jint subsampling,
    jint tuneMode,
    jint maxThreads,
    jboolean preserveAlpha,
    jint colorSpaceMode,
    jbyteArray iccProfile
) {
    if (!bitmap || !outputPath) {
        return env->NewStringUTF("ERROR: Parameter bitmap/path tidak valid");
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        return env->NewStringUTF("ERROR: Gagal membaca info Android Bitmap");
    }
    if (info.width == 0 || info.height == 0) {
        return env->NewStringUTF("ERROR: Dimensi bitmap tidak valid");
    }
    if (info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) {
        return env->NewStringUTF("ERROR: Bitmap harus berformat ARGB_8888");
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, bitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        return env->NewStringUTF("ERROR: Gagal mengunci buffer pixel Bitmap");
    }

    avifPixelFormat yuvFormat = AVIF_PIXEL_FORMAT_YUV420;
    if (lossless || subsampling == 444) {
        yuvFormat = AVIF_PIXEL_FORMAT_YUV444;
    } else if (subsampling == 422) {
        yuvFormat = AVIF_PIXEL_FORMAT_YUV422;
    }

    avifImage* image = avifImageCreate(info.width, info.height, 8, yuvFormat);
    if (!image) {
        AndroidBitmap_unlockPixels(env, bitmap);
        return env->NewStringUTF("ERROR: Alokasi avifImage gagal");
    }

    // Accurate CICP (nclx) color tagging matching pixel color space
    // colorSpaceMode == 1 -> Display P3 (SMPTE 432-1 D65 primaries + sRGB transfer)
    // colorSpaceMode == 0 -> sRGB (BT.709 primaries + sRGB transfer)
    image->yuvRange = AVIF_RANGE_FULL;
    if (colorSpaceMode == 1) {
        image->colorPrimaries = AVIF_COLOR_PRIMARIES_SMPTE432;
        image->transferCharacteristics = AVIF_TRANSFER_CHARACTERISTICS_SRGB;
    } else {
        image->colorPrimaries = AVIF_COLOR_PRIMARIES_BT709;
        image->transferCharacteristics = AVIF_TRANSFER_CHARACTERISTICS_SRGB;
    }
    image->matrixCoefficients = lossless ? AVIF_MATRIX_COEFFICIENTS_IDENTITY : AVIF_MATRIX_COEFFICIENTS_BT709;

    if (iccProfile != nullptr) {
        jsize iccLen = env->GetArrayLength(iccProfile);
        if (iccLen > 0) {
            jbyte* iccBytes = env->GetByteArrayElements(iccProfile, nullptr);
            if (iccBytes) {
                avifResult iccRes = avifImageSetProfileICC(
                    image,
                    reinterpret_cast<const uint8_t*>(iccBytes),
                    static_cast<size_t>(iccLen)
                );
                if (iccRes != AVIF_RESULT_OK) {
                    LOGE("Gagal menyematkan ICC profile: %s", avifResultToString(iccRes));
                }
                env->ReleaseByteArrayElements(iccProfile, iccBytes, JNI_ABORT);
            }
        }
    }

    avifRGBImage rgb;
    avifRGBImageSetDefaults(&rgb, image);
    rgb.format = AVIF_RGB_FORMAT_RGBA;
    rgb.depth = 8;
    rgb.ignoreAlpha = preserveAlpha ? AVIF_FALSE : AVIF_TRUE;
    rgb.alphaPremultiplied = preserveAlpha ? AVIF_TRUE : AVIF_FALSE;
    rgb.pixels = static_cast<uint8_t*>(pixels);
    rgb.rowBytes = info.stride;

    avifResult rgbRes = avifImageRGBToYUV(image, &rgb);
    AndroidBitmap_unlockPixels(env, bitmap);

    if (rgbRes != AVIF_RESULT_OK) {
        avifImageDestroy(image);
        std::string err = std::string("ERROR: Konversi RGB->YUV gagal: ") + avifResultToString(rgbRes);
        return env->NewStringUTF(err.c_str());
    }

    avifEncoder* encoder = avifEncoderCreate();
    if (!encoder) {
        avifImageDestroy(image);
        return env->NewStringUTF("ERROR: Gagal inisialisasi avifEncoder");
    }

    encoder->maxThreads = std::max(1, std::min(16, static_cast<int>(maxThreads)));
    encoder->speed = std::max(0, std::min(10, static_cast<int>(speed)));

    if (lossless) {
        encoder->quality = AVIF_QUALITY_LOSSLESS;
        encoder->qualityAlpha = AVIF_QUALITY_LOSSLESS;
    } else {
        int q = std::max(1, std::min(100, static_cast<int>(quality)));
        encoder->quality = q;
        encoder->qualityAlpha = std::min(100, q + 8);
    }

    // Perceptual Tuning (1:1 dengan Hyperbit Desktop: 0=Auto, 1=IQ, 2=SSIM, 3=PSNR)
    const char* tuneStr = nullptr;
    if (!lossless) {
        if (tuneMode == 1) tuneStr = "iq";
        else if (tuneMode == 2) tuneStr = "ssim";
        else if (tuneMode == 3) tuneStr = "psnr";
    }
    if (tuneStr != nullptr) {
        avifResult tuneRes = avifEncoderSetCodecSpecificOption(encoder, "tune", tuneStr);
        if (tuneRes != AVIF_RESULT_OK) {
            LOGE("Tune '%s' dilewati: %s", tuneStr, avifResultToString(tuneRes));
        }
    }

    avifRWData avifOutput = AVIF_DATA_EMPTY;
    avifResult encRes = encodeWithLargeStack(encoder, image, &avifOutput);
    avifEncoderDestroy(encoder);
    avifImageDestroy(image);

    if (encRes != AVIF_RESULT_OK) {
        avifRWDataFree(&avifOutput);
        std::string err = std::string("ERROR: Encode AVIF gagal: ") + avifResultToString(encRes);
        return env->NewStringUTF(err.c_str());
    }

    const char* pathC = env->GetStringUTFChars(outputPath, nullptr);
    FILE* f = std::fopen(pathC, "wb");
    if (!f) {
        env->ReleaseStringUTFChars(outputPath, pathC);
        avifRWDataFree(&avifOutput);
        return env->NewStringUTF("ERROR: Gagal membuka file output AVIF");
    }

    size_t written = std::fwrite(avifOutput.data, 1, avifOutput.size, f);
    std::fclose(f);
    env->ReleaseStringUTFChars(outputPath, pathC);

    bool ok = (written == avifOutput.size);
    avifRWDataFree(&avifOutput);

    if (!ok) {
        return env->NewStringUTF("ERROR: Penulisan data AVIF tidak lengkap");
    }
    return env->NewStringUTF("OK");
}

JNIEXPORT jobject JNICALL
Java_id_hyperbit_avif_NativeAvifBridge_decodeAvifToBitmap(
    JNIEnv* env,
    jclass,
    jstring inputPath
) {
    if (!inputPath) return nullptr;
    const char* pathC = env->GetStringUTFChars(inputPath, nullptr);

    avifDecoder* decoder = avifDecoderCreate();
    if (!decoder) {
        env->ReleaseStringUTFChars(inputPath, pathC);
        return nullptr;
    }

    avifResult res = avifDecoderSetIOFile(decoder, pathC);
    env->ReleaseStringUTFChars(inputPath, pathC);

    if (res != AVIF_RESULT_OK ||
        avifDecoderParse(decoder) != AVIF_RESULT_OK ||
        avifDecoderNextImage(decoder) != AVIF_RESULT_OK) {
        avifDecoderDestroy(decoder);
        return nullptr;
    }

    const int w = static_cast<int>(decoder->image->width);
    const int h = static_cast<int>(decoder->image->height);
    if (w <= 0 || h <= 0) {
        avifDecoderDestroy(decoder);
        return nullptr;
    }

    const bool isDisplayP3 = (decoder->image->colorPrimaries == AVIF_COLOR_PRIMARIES_SMPTE432);

    jclass bitmapCls = env->FindClass("android/graphics/Bitmap");
    jclass configCls = env->FindClass("android/graphics/Bitmap$Config");
    jfieldID argbField = env->GetStaticFieldID(configCls, "ARGB_8888", "Landroid/graphics/Bitmap$Config;");
    jobject argbObj = env->GetStaticObjectField(configCls, argbField);

    jobject outBitmap = nullptr;

    // Create Bitmap tagged with the exact AVIF ColorSpace (Display P3 or sRGB)
    jclass csCls = env->FindClass("android/graphics/ColorSpace");
    jclass csNamedCls = env->FindClass("android/graphics/ColorSpace$Named");
    if (csCls && csNamedCls) {
        jfieldID namedField = env->GetStaticFieldID(
            csNamedCls,
            isDisplayP3 ? "DISPLAY_P3" : "SRGB",
            "Landroid/graphics/ColorSpace$Named;"
        );
        jmethodID getCsMid = env->GetStaticMethodID(
            csCls,
            "get",
            "(Landroid/graphics/ColorSpace$Named;)Landroid/graphics/ColorSpace;"
        );
        jmethodID createCsMid = env->GetStaticMethodID(
            bitmapCls,
            "createBitmap",
            "(IILandroid/graphics/Bitmap$Config;ZLandroid/graphics/ColorSpace;)Landroid/graphics/Bitmap;"
        );
        if (namedField && getCsMid && createCsMid) {
            jobject namedObj = env->GetStaticObjectField(csNamedCls, namedField);
            jobject csObj = env->CallStaticObjectMethod(csCls, getCsMid, namedObj);
            if (!env->ExceptionCheck() && csObj) {
                outBitmap = env->CallStaticObjectMethod(bitmapCls, createCsMid, w, h, argbObj, JNI_TRUE, csObj);
            }
        }
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            outBitmap = nullptr;
        }
    }

    if (!outBitmap) {
        jmethodID createMid = env->GetStaticMethodID(
            bitmapCls,
            "createBitmap",
            "(IILandroid/graphics/Bitmap$Config;)Landroid/graphics/Bitmap;"
        );
        outBitmap = env->CallStaticObjectMethod(bitmapCls, createMid, w, h, argbObj);
    }

    if (env->ExceptionCheck() || !outBitmap) {
        env->ExceptionClear();
        avifDecoderDestroy(decoder);
        return nullptr;
    }

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, outBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) {
        avifDecoderDestroy(decoder);
        return nullptr;
    }

    void* pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS || !pixels) {
        avifDecoderDestroy(decoder);
        return nullptr;
    }

    avifRGBImage rgb;
    avifRGBImageSetDefaults(&rgb, decoder->image);
    rgb.format = AVIF_RGB_FORMAT_RGBA;
    rgb.depth = 8;
    rgb.alphaPremultiplied = AVIF_TRUE;
    rgb.pixels = static_cast<uint8_t*>(pixels);
    rgb.rowBytes = info.stride;

    avifResult convRes = avifImageYUVToRGB(decoder->image, &rgb);
    AndroidBitmap_unlockPixels(env, outBitmap);
    avifDecoderDestroy(decoder);

    if (convRes != AVIF_RESULT_OK) {
        return nullptr;
    }
    return outBitmap;
}

} // extern "C"
