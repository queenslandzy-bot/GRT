package dev.apfworkbench

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.zip.Deflater
import java.util.zip.Inflater
import org.tukaani.xz.LZMAInputStream

/*
 * Format APF (hasil analisis langsung file Assets.apf), semua little-endian:
 *
 * Header 60 byte:
 *   0  magic "FPUV"
 *   4  u32 versi (8)
 *   8  u32 hash (asal belum diketahui, dipertahankan apa adanya)
 *   12 u32 jumlah entri
 *   16 u32 ukuran direktori (byte)
 *   20 u32 FNV-1a dari seluruh byte direktori
 *   24 32 byte nama platform (mis. "GooglePlay")
 *   56 u32 FNV-1a dari 56 byte pertama header
 * Data: mulai offset 60, berurutan.
 * Direktori: di akhir file, per entri:
 *   nama (UTF-8, diakhiri 0) | u32 offset | u32 ukuran asli | u32 ukuran terkompresi
 *   | u32 FNV-1a(data asli) | u16 tipe | u16 flag (0 = mentah, 1 = zlib, 2 = LZMA mentah)
 * Entri LZMA: 5 byte awal (props + dict size), lalu aliran LZMA tanpa field ukuran.
 */

const val HEADER_SIZE = 60
const val FLAG_STORED = 0
const val FLAG_ZLIB = 1
const val FLAG_LZMA = 2

/** Opsi eksperimen repack. h8Mode: 0 = pertahankan hash header 0x08, 1 = nol, 2 = FNV direktori. */
class RepackOptions(val stored: Boolean = false, val h8Mode: Int = 0)

fun fnv1a(b: ByteArray, off: Int = 0, len: Int = b.size - off): Int {
    var h = 0x811c9dc5.toInt()
    for (i in off until off + len) {
        h = (h xor (b[i].toInt() and 0xff)) * 0x01000193
    }
    return h
}

data class ApfEntry(
    val name: String,
    val offset: Long,
    val usize: Long,
    val csize: Long,
    val hash: Int,
    val type: Int,
    val flag: Int,
) {
    val shortName: String get() = name.substringAfterLast('/')
    val flagLabel: String
        get() = when (flag) {
            FLAG_STORED -> "mentah"
            FLAG_ZLIB -> "zlib"
            FLAG_LZMA -> "lzma"
            else -> "?"
        }
}

private val LE = ByteOrder.LITTLE_ENDIAN

class ApfArchive private constructor(
    private val ch: FileChannel,
    private val closer: Closeable?,
    val header: ByteArray,
    val entries: List<ApfEntry>,
) : Closeable {

    private val byName = entries.associateBy { it.name }

    override fun close() {
        runCatching { ch.close() }
        runCatching { closer?.close() }
    }

    private fun readAt(pos: Long, len: Int): ByteArray {
        val buf = ByteBuffer.allocate(len)
        var p = pos
        while (buf.hasRemaining()) {
            val n = ch.read(buf, p)
            if (n < 0) throw EOFException("file APF terpotong")
            p += n
        }
        return buf.array()
    }

    fun readRaw(e: ApfEntry): ByteArray = readAt(e.offset, e.csize.toInt())

    /** Data asli (sudah didekompres) dari satu entri. */
    fun read(e: ApfEntry): ByteArray {
        val raw = readRaw(e)
        val usize = e.usize.toInt()
        return when (e.flag) {
            FLAG_STORED -> raw
            FLAG_ZLIB -> {
                val inf = Inflater()
                inf.setInput(raw)
                val out = ByteArray(usize)
                var n = 0
                while (n < usize && !inf.finished()) {
                    val r = inf.inflate(out, n, usize - n)
                    if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break
                    n += r
                }
                inf.end()
                require(n == usize) { "zlib: ukuran tidak cocok pada ${e.name}" }
                out
            }
            FLAG_LZMA -> {
                val props = raw[0]
                val dict = ByteBuffer.wrap(raw, 1, 4).order(LE).getInt().toLong() and 0xffffffffL
                // dict boleh diperkecil sampai ukuran data asli, hemat memori di HP
                val ds = maxOf(4096L, minOf(dict, e.usize)).toInt()
                val out = ByteArray(usize)
                LZMAInputStream(ByteArrayInputStream(raw, 5, raw.size - 5), e.usize, props, ds).use {
                    DataInputStream(it).readFully(out)
                }
                out
            }
            else -> error("flag kompresi tidak dikenal: ${e.flag}")
        }
    }

    private fun zlib(data: ByteArray): ByteArray {
        val d = Deflater(4)
        d.setInput(data)
        d.finish()
        val bos = ByteArrayOutputStream(maxOf(64, data.size / 2))
        val buf = ByteArray(64 * 1024)
        while (!d.finished()) bos.write(buf, 0, d.deflate(buf))
        d.end()
        return bos.toByteArray()
    }

    fun find(name: String): ApfEntry? = byName[name]

    /** Periksa struktur file dan isi entri [names] (dipakai setelah repack). null = OK. */
    fun verifyAfterRepack(names: Collection<String>): String? {
        val size = ch.size()
        val hb = ByteBuffer.wrap(header).order(LE)
        if (hb.getInt(56) != fnv1a(header, 0, 56)) return "hash header (0x38) salah"
        val dirSize = hb.getInt(16).toLong() and 0xffffffffL
        val dir = readAt(size - dirSize, dirSize.toInt())
        if (hb.getInt(20) != fnv1a(dir)) return "hash direktori salah"
        if (hb.getInt(12) != entries.size) return "jumlah entri tidak cocok"
        var pos = HEADER_SIZE.toLong()
        for (e in entries.sortedBy { it.offset }) {
            if (e.offset != pos) return "celah atau tumpang tindih di ${e.name}"
            pos += e.csize
        }
        if (pos != size - dirSize) return "data tidak berakhir tepat di awal direktori"
        val bad = names.filter { n ->
            val e = byName[n]
            e == null || !runCatching { val x = read(e); x.size.toLong() == e.usize && fnv1a(x) == e.hash }.getOrDefault(false)
        }
        return if (bad.isEmpty()) null else "isi entri rusak: ${bad.take(3).joinToString()}"
    }

    /**
     * Tulis APF baru. Entri di [edits] (nama -> pembuat isi baru) disimpan ulang dengan zlib,
     * entri lain disalin apa adanya. Urutan data dipertahankan seperti file asli.
     * Isi baru dikompres lebih dulu ke file sementara di [tmpDir] agar memori tetap hemat.
     */
    fun repack(out: OutputStream, edits: Map<String, () -> ByteArray>, tmpDir: File, opts: RepackOptions, onProgress: (Float) -> Unit) {
        class Blob(val file: File, val usize: Int, val csize: Int, val hash: Int, val flag: Int)

        tmpDir.deleteRecursively()
        tmpDir.mkdirs()
        val blobs = HashMap<String, Blob>()
        var done = 0
        for ((name, producer) in edits) {
            if (name !in byName) continue
            val data = producer()
            val comp = if (opts.stored) data else zlib(data)
            val f = File(tmpDir, "b$done.tmp")
            f.writeBytes(comp)
            blobs[name] = Blob(f, data.size, comp.size, fnv1a(data), if (opts.stored) FLAG_STORED else FLAG_ZLIB)
            done++
            onProgress(0.3f * done / maxOf(1, edits.size))
        }

        val order = entries.sortedBy { it.offset }
        val meta = HashMap<String, ApfEntry>()
        var pos = HEADER_SIZE.toLong()
        for (e in order) {
            val b = blobs[e.name]
            val ne = if (b != null) {
                ApfEntry(e.name, pos, b.usize.toLong(), b.csize.toLong(), b.hash, e.type, b.flag)
            } else {
                e.copy(offset = pos)
            }
            meta[e.name] = ne
            pos += ne.csize
        }
        require(pos < 0xFFFFFFFFL) { "hasil melebihi batas 4 GB" }

        val dirBos = ByteArrayOutputStream()
        for (e in entries) {
            val m = meta.getValue(e.name)
            dirBos.write(e.name.toByteArray(Charsets.UTF_8))
            dirBos.write(0)
            val bb = ByteBuffer.allocate(20).order(LE)
            bb.putInt(m.offset.toInt()).putInt(m.usize.toInt()).putInt(m.csize.toInt())
                .putInt(m.hash).putShort(m.type.toShort()).putShort(m.flag.toShort())
            dirBos.write(bb.array())
        }
        val dir = dirBos.toByteArray()

        val hdr = header.copyOf()
        val hb = ByteBuffer.wrap(hdr).order(LE)
        hb.putInt(12, entries.size)
        hb.putInt(16, dir.size)
        hb.putInt(20, fnv1a(dir))
        when (opts.h8Mode) {
            1 -> hb.putInt(8, 0)
            2 -> hb.putInt(8, fnv1a(dir))
        }
        hb.putInt(56, fnv1a(hdr, 0, 56))

        out.write(hdr)
        val total = pos.toFloat()
        var written = HEADER_SIZE.toLong()
        val buf = ByteBuffer.allocate(256 * 1024)
        for (e in order) {
            val b = blobs[e.name]
            if (b != null) {
                b.file.inputStream().use { it.copyTo(out) }
                b.file.delete()
                written += b.csize
            } else {
                var p = e.offset
                var left = e.csize
                while (left > 0) {
                    buf.clear()
                    buf.limit(minOf(left, buf.capacity().toLong()).toInt())
                    val n = ch.read(buf, p)
                    if (n < 0) throw EOFException("file APF terpotong")
                    out.write(buf.array(), 0, n)
                    p += n
                    left -= n
                    written += n
                }
            }
            onProgress(0.3f + 0.7f * (written / total))
        }
        out.write(dir)
        out.flush()
        tmpDir.deleteRecursively()
        onProgress(1f)
    }

    companion object {
        fun open(ch: FileChannel, closer: Closeable?): ApfArchive {
            val size = ch.size()
            require(size > HEADER_SIZE) { "file terlalu kecil" }
            val tmp = ApfReader(ch)
            val header = tmp.readAt(0, HEADER_SIZE)
            require(String(header, 0, 4, Charsets.US_ASCII) == "FPUV") { "bukan file APF (magic salah)" }
            val hb = ByteBuffer.wrap(header).order(LE)
            val dirSize = hb.getInt(16).toLong() and 0xffffffffL
            require(dirSize in 1 until size) { "ukuran direktori tidak valid" }
            val dir = tmp.readAt(size - dirSize, dirSize.toInt())

            val list = ArrayList<ApfEntry>(hb.getInt(12))
            var p = 0
            while (p < dir.size) {
                var e = p
                while (dir[e] != 0.toByte()) e++
                val name = String(dir, p, e - p, Charsets.UTF_8)
                val d = ByteBuffer.wrap(dir, e + 1, 20).order(LE)
                val off = d.getInt().toLong() and 0xffffffffL
                val us = d.getInt().toLong() and 0xffffffffL
                val cs = d.getInt().toLong() and 0xffffffffL
                val h = d.getInt()
                val t = d.getShort().toInt() and 0xffff
                val f = d.getShort().toInt() and 0xffff
                list.add(ApfEntry(name, off, us, cs, h, t, f))
                p = e + 21
            }
            return ApfArchive(ch, closer, header, list)
        }
    }
}

private class ApfReader(private val ch: FileChannel) {
    fun readAt(pos: Long, len: Int): ByteArray {
        val buf = ByteBuffer.allocate(len)
        var p = pos
        while (buf.hasRemaining()) {
            val n = ch.read(buf, p)
            if (n < 0) throw EOFException("file APF terpotong")
            p += n
        }
        return buf.array()
    }
}
