package id.hyperbit.avif

import android.graphics.Bitmap

object NativeAvifBridge {
    val isAvailable: Boolean
    val loadError: String?

    init {
        var loaded = false
        var err: String? = null
        try {
            System.loadLibrary("hyperbit_avif_jni")
            loaded = true
        } catch (t: Throwable) {
            err = t.message ?: t.javaClass.simpleName
        }
        isAvailable = loaded
        loadError = err
    }

    @JvmStatic
    external fun getAvifVersion(): String

    @JvmStatic
    external fun sharpenBitmapNative(bitmap: Bitmap, strengthLevel: Int)

    @JvmStatic
    external fun encodeBitmapToAvif(
        bitmap: Bitmap,
        outputPath: String,
        quality: Int,
        speed: Int,
        lossless: Boolean,
        subsampling: Int,
        tuneMode: Int,
        maxThreads: Int,
        preserveAlpha: Boolean,
        colorSpaceMode: Int,
        iccProfile: ByteArray?
    ): String

    @JvmStatic
    external fun decodeAvifToBitmap(inputPath: String): Bitmap?
}
