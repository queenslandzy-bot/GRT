package dev.apfworkbench

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class ApfViewModel(private val app: Application) : AndroidViewModel(app) {
    val root = File(Environment.getExternalStorageDirectory(), "ApfWorkbench")
    val inputDir = File(root, "input")
    val outputDir = File(root, "output")
    private val workDir = File(root, "work")

    var hasAccess by mutableStateOf(false); private set
    var files by mutableStateOf<List<File>>(emptyList()); private set
    var archive by mutableStateOf<ApfArchive?>(null); private set
    var apfName by mutableStateOf(""); private set
    var query by mutableStateOf("")
    var onlyTextures by mutableStateOf(true)
    var storedMode by mutableStateOf(false)
    var h8Mode by mutableStateOf(0)
    var selected by mutableStateOf<ApfEntry?>(null)
    var busy by mutableStateOf(false); private set
    var progress by mutableStateOf(0f); private set
    var status by mutableStateOf(""); private set
    var message by mutableStateOf<String?>(null)
    private var srcFile: File? = null

    val texturesDir: File get() = File(workDir, "$apfName/textures")
    private val manifestFile: File get() = File(workDir, "$apfName/manifest.tsv")

    fun refreshAccess() {
        hasAccess = if (Build.VERSION.SDK_INT >= 30) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(app, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                PackageManager.PERMISSION_GRANTED
        }
        if (hasAccess) {
            inputDir.mkdirs(); outputDir.mkdirs(); workDir.mkdirs()
            refreshFiles()
        }
    }

    fun refreshFiles() {
        files = inputDir.listFiles { f -> f.isFile && f.name.endsWith(".apf", ignoreCase = true) }
            ?.sortedBy { it.name.lowercase() } ?: emptyList()
    }

    private fun work(block: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            busy = true
            progress = 0f
            try {
                block()
            } catch (t: Throwable) {
                message = "Gagal: ${t.message ?: t.javaClass.simpleName}"
            } finally {
                busy = false
                status = ""
            }
        }
    }

    fun open(f: File) = work {
        status = "Membuka ${f.name}…"
        archive?.close()
        archive = null
        val raf = RandomAccessFile(f, "r")
        val a = try {
            ApfArchive.open(raf.channel, raf)
        } catch (t: Throwable) {
            raf.close()
            throw t
        }
        srcFile = f
        apfName = f.nameWithoutExtension
        query = ""
        archive = a
    }

    fun close() {
        archive?.close()
        archive = null
        selected = null
    }

    private fun loadManifest(): MutableMap<String, Pair<Long, Long>> {
        val m = ConcurrentHashMap<String, Pair<Long, Long>>()
        val f = manifestFile
        if (f.exists()) {
            f.forEachLine { line ->
                val p = line.split('\t')
                if (p.size == 3) {
                    val t = p[1].toLongOrNull()
                    val l = p[2].toLongOrNull()
                    if (t != null && l != null) m[p[0]] = Pair(t, l)
                }
            }
        }
        return m
    }

    private fun saveManifest(m: Map<String, Pair<Long, Long>>) {
        manifestFile.parentFile?.mkdirs()
        manifestFile.bufferedWriter().use { w ->
            for ((k, v) in m) w.write("$k\t${v.first}\t${v.second}\n")
        }
    }

    /** Dekode tekstur ke PNG di folder work. File PNG yang sudah ada tidak ditimpa. */
    fun extract(list: List<ApfEntry>) {
        val a = archive ?: return
        work {
            val dir = texturesDir
            dir.mkdirs()
            val targets = list.filter { TextureIo.isTextureName(it.name) }
            if (targets.isEmpty()) {
                message = "Tidak ada tekstur pada daftar ini."
                return@work
            }
            val manifest = loadManifest()
            val ok = AtomicInteger(); val skipped = AtomicInteger()
            val unsupported = AtomicInteger(); val failed = AtomicInteger()
            val done = AtomicInteger()
            status = "Mengekstrak ${targets.size} tekstur…"
            val pool = Executors.newFixedThreadPool(3)
            try {
                val futures = targets.map { e ->
                    pool.submit(Runnable {
                        try {
                            val rel = TextureIo.relPath(e.name)
                            val out = File(dir, rel)
                            if (out.exists()) {
                                skipped.incrementAndGet()
                            } else {
                                val data = a.read(e)
                                if (!TextureCodec.supported(data)) {
                                    unsupported.incrementAndGet()
                                } else {
                                    TextureIo.toPng(data, out)
                                    manifest[rel] = Pair(out.lastModified(), out.length())
                                    ok.incrementAndGet()
                                }
                            }
                        } catch (t: Throwable) {
                            failed.incrementAndGet()
                        }
                        progress = done.incrementAndGet().toFloat() / targets.size
                    })
                }
                futures.forEach { it.get() }
            } finally {
                pool.shutdown()
            }
            saveManifest(manifest)
            message = "Selesai: ${ok.get()} diekstrak, ${skipped.get()} dilewati (sudah ada), " +
                "${unsupported.get()} format belum didukung, ${failed.get()} gagal.\nFolder: ${dir.path}"
        }
    }

    /** Bangun APF baru dari file asli + semua PNG yang berubah sejak diekstrak. */
    fun repack() {
        val a = archive ?: return
        val src = srcFile ?: return
        work {
            val dir = texturesDir
            val manifest = loadManifest()
            val changed = HashMap<String, () -> ByteArray>()
            if (dir.exists()) {
                dir.walkTopDown().filter { it.isFile && it.extension.equals("png", ignoreCase = true) }.forEach { f ->
                    val rel = f.relativeTo(dir).path.replace(File.separatorChar, '/')
                    val name = TextureIo.entryName(rel)
                    val e = a.find(name) ?: return@forEach
                    val rec = manifest[rel]
                    if (rec == null || rec.first != f.lastModified() || rec.second != f.length()) {
                        changed[name] = {
                            try {
                                TextureIo.fromPng(f, a.read(e))
                            } catch (t: Throwable) {
                                throw IllegalStateException("${e.shortName}: ${t.message ?: t.javaClass.simpleName}")
                            }
                        }
                    }
                }
            }
            if (changed.isEmpty()) {
                message = "Tidak ada PNG yang berubah. Edit atau ganti PNG di:\n${dir.path}"
                return@work
            }
            status = "Repack ${changed.size} tekstur…"
            outputDir.mkdirs()
            val tmp = File(outputDir, src.name + ".tmp")
            val dest = File(outputDir, src.name)
            val opts = RepackOptions(stored = storedMode, h8Mode = h8Mode)
            FileOutputStream(tmp).buffered(1 shl 20).use { out ->
                a.repack(out, changed, File(app.cacheDir, "repack"), opts) { progress = it }
            }
            dest.delete()
            if (!tmp.renameTo(dest)) error("tidak bisa menulis ${dest.path}")
            status = "Memverifikasi hasil…"
            val raf = RandomAccessFile(dest, "r")
            val verdict = try {
                ApfArchive.open(raf.channel, raf).verifyAfterRepack(changed.keys)
            } finally {
                raf.close()
            }
            val h8Label = listOf("asli", "nol", "FNV direktori")[h8Mode]
            message = "Repack selesai (${changed.size} tekstur diganti).\n" +
                (if (verdict == null) "Verifikasi struktur: OK" else "Verifikasi GAGAL: $verdict") +
                "\nOpsi: kompresi ${if (storedMode) "tanpa" else "zlib"}, hash 0x08 $h8Label" +
                "\nHasil: ${dest.path}\nBackup APF asli sebelum menimpa file game."
        }
    }

    override fun onCleared() {
        archive?.close()
    }
}
