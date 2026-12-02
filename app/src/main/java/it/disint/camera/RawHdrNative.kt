package it.disint.camera

import android.graphics.Bitmap
import java.nio.ByteBuffer

object RawHdrNative {
    init {
        System.loadLibrary("disint_hdr")
    }

    external fun createRawSession(width: Int, height: Int, cfaPattern: Int): Long

    external fun addRaw16Frame(
        sessionPtr: Long,
        rawBuf: ByteBuffer,
        rowStrideBytes: Int,
        blackLevels: FloatArray,
        whiteLevel: Float,
        lscMap: FloatArray?,
        lscCols: Int,
        lscRows: Int,
        gyroRadSec: Float
    ): Boolean

    /**
     * Ritorna il numero di frame effettivamente fusi (0 in caso di errore).
     */
    external fun processRawToBitmap(
        sessionPtr: Long,
        wbGains: FloatArray,
        camToSrgbMat: FloatArray,
        noiseS: Float,
        noiseO: Float,
        digitalGain: Float,
        hdrStrength: Float,
        detailStrength: Float,
        colorProfile: Int,
        iso: Int,
        outBitmap: Bitmap
    ): Int

    external fun processRawAstroToBitmap(
        sessionPtr: Long,
        wbGains: FloatArray,
        camToSrgbMat: FloatArray,
        detailStrength: Float,
        colorProfile: Int,
        outBitmap: Bitmap
    ): Int

    external fun releaseRawSession(sessionPtr: Long)
}
