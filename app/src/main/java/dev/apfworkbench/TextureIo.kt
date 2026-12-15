package dev.apfworkbench

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import java.io.FileOutputStream

/** Jembatan antara TextureCodec (array ARGB) dan file PNG. */
object TextureIo {
    const val PREFIX = "VuTextureAsset/"

    fun isTextureName(name: String) = name.startsWith(PREFIX)

    /** "VuTextureAsset/Car/Decal/X" -> "Car/Decal/X.png" */
    fun relPath(name: String) = name.removePrefix(PREFIX) + ".png"

    /** "Car/Decal/X.png" -> "VuTextureAsset/Car/Decal/X" */
    fun entryName(rel: String) = PREFIX + rel.removeSuffix(".png")

    fun toPng(asset: ByteArray, out: File) {
        val d = TextureCodec.decode(asset)
        val bmp = Bitmap.createBitmap(d.argb, d.width, d.height, Bitmap.Config.ARGB_8888)
        out.parentFile?.mkdirs()
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
    }

    /** Baca PNG, skala ke ukuran tekstur asli bila perlu, encode ke format tekstur asli. */
    fun fromPng(png: File, original: ByteArray): ByteArray {
        val w = TextureCodec.width(original)
        val h = TextureCodec.height(original)
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        var bmp = BitmapFactory.decodeFile(png.path, opts) ?: error("PNG tidak valid: ${png.name}")
        if (bmp.width != w || bmp.height != h) {
            val scaled = Bitmap.createScaledBitmap(bmp, w, h, true)
            bmp.recycle()
            bmp = scaled
        }
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        bmp.recycle()
        return TextureCodec.encode(original, px, w, h)
    }
}
