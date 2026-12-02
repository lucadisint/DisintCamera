package it.disint.camera

import android.graphics.Bitmap
import java.nio.ByteBuffer

object HdrNative {
    init {
        System.loadLibrary("disint_hdr")
    }

    const val MODE_MERTENS_HDR = 0
    const val MODE_NIGHT_STACK = 1
    const val MODE_PRO_SINGLE = 2
    const val MODE_SYNTHETIC_HDR = 3
    const val MODE_ND_SILK_WATER = 4
    const val MODE_ND_LIGHT_TRAILS = 5
    const val MODE_FOCUS_STACK = 6

    external fun createSession(width: Int, height: Int): Long
    external fun addYuvFrame(
        sessionPtr: Long,
        yBuf: ByteBuffer,
        uBuf: ByteBuffer,
        vBuf: ByteBuffer,
        yRowStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int
    )

    external fun addBitmapFrame(sessionPtr: Long, bitmap: Bitmap): Boolean

    external fun processToBitmap(
        sessionPtr: Long,
        mode: Int,
        detailStrength: Float,
        colorProfile: Int,
        iso: Int,
        outBitmap: Bitmap
    ): Boolean

    external fun fuseMoonAndCity(
        cityBitmap: Bitmap,
        moonBitmap: Bitmap,
        outBitmap: Bitmap
    ): Boolean

    external fun getFrameMeanLums(sessionPtr: Long): IntArray
    external fun exportFrameToBitmap(sessionPtr: Long, frameIndex: Int, outBitmap: Bitmap): Boolean

    external fun sharpenStoryBitmap(inOutBitmap: Bitmap, amount: Float): Boolean

    external fun releaseSession(sessionPtr: Long)
}
