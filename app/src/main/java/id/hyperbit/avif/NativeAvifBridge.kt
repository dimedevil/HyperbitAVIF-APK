package id.hyperbit.avif

import android.graphics.Bitmap

object NativeAvifBridge {
    init {
        System.loadLibrary("hyperbit_avif_jni")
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
        iccProfile: ByteArray?
    ): String

    @JvmStatic
    external fun decodeAvifToBitmap(inputPath: String): Bitmap?
}
