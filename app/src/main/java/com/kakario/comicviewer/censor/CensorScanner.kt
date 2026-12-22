package com.kakario.comicviewer.censor

import android.content.Context
import com.kakario.comicviewer.data.FtpServer
import com.kakario.comicviewer.data.SettingsStore
import com.kakario.comicviewer.ftp.FtpBrowser
import com.kakario.comicviewer.model.FileEntry
import com.kakario.comicviewer.model.RangeSource
import com.kakario.comicviewer.thumb.ThumbOrigin
import com.kakario.comicviewer.thumb.ThumbnailLoader
import com.kakario.comicviewer.thumb.ZipCover
import com.kakario.comicviewer.viewer.ImageCodec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.coroutineContext

/**
 * 모자이크·검은띠 검사: 썸네일 갱신이 끝난 폴더의 책을 한 권씩 열어 쪽마다 검사하고 결과를 기억한다.
 * 결과는 책장 표지 오른쪽 위에 (유모)·(검은띠)로 표시.
 */
class CensorScanner private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settings = SettingsStore(context)
    private val thumbs = ThumbnailLoader.get(context)

    // ───────── 결과 저장 (책 키 → 표시 비트)
    private val file = File(context.filesDir, "censor-v1.tsv")
    private val results = ConcurrentHashMap<String, Int>().apply {
        runCatching {
            file.takeIf { it.exists() }?.forEachLine { line ->
                val i = line.lastIndexOf('\t')
                if (i > 0) line.substring(i + 1).toIntOrNull()?.let { put(line.substring(0, i), it) }
            }
        }
    }
    private val _version = MutableStateFlow(0)
    /** 결과가 바뀔 때마다 올라감 (책장 다시 그리기용) */
    val version: StateFlow<Int> = _version

    /** null = 아직 검사 안 함. 비트: MOSAIC, BAR */
    fun flags(origin: ThumbOrigin, entry: FileEntry): Int? = results[thumbs.keyFor(origin, entry)]

    private fun save(key: String, flags: Int) {
        results[key] = flags
        synchronized(this) { runCatching { file.appendText("$key\t$flags\n") } }
        _version.value++
    }

    fun clearAll() {
        results.clear()
        synchronized(this) { file.delete() }
        _version.value++
    }

    fun forget(origin: ThumbOrigin, entry: FileEntry) {
        results.remove(thumbs.keyFor(origin, entry))
        _version.value++
    }

    // ───────── 차례 (한 번에 한 폴더)
    data class Status(val label: String, val done: Int, val total: Int, val waiting: Int)

    private val _status = MutableStateFlow<Status?>(null)
    val status: StateFlow<Status?> = _status

    private data class FolderJob(val origin: ThumbOrigin, val path: String, val label: String, val zips: List<FileEntry>)

    private val queue = ArrayDeque<FolderJob>()
    private var worker: Job? = null

    /** 썸네일 갱신이 끝난 폴더를 차례에 올린다 (이미 검사한 책은 건너뜀). */
    @Synchronized
    fun enqueue(origin: ThumbOrigin, path: String, label: String, zips: List<FileEntry>) {
        if (settings.censorScan == 0) return
        val need = zips.filter { it.isComicArchive && flags(origin, it) == null }
        if (need.isEmpty()) return
        queue.removeAll { it.origin == origin && it.path == path }
        queue.addLast(FolderJob(origin, path, label, need))
        if (worker?.isActive != true) worker = scope.launch { run() }
    }

    @Synchronized
    fun stopAll() {
        queue.clear()
        worker?.cancel()
        worker = null
        _status.value = null
    }

    @Synchronized
    private fun next(): FolderJob? = queue.removeFirstOrNull()

    private suspend fun run() {
        try {
            while (true) {
                val job = next() ?: break
                for ((i, e) in job.zips.withIndex()) {
                    if (!coroutineContext.isActive) return
                    if (settings.censorScan == 0) { stopAll(); return }
                    _status.value = Status(job.label, i, job.zips.size, synchronized(this) { queue.size })
                    thumbs.paused.first { !it } // 만화 보는 중엔 쉼
                    if (flags(job.origin, e) != null) continue
                    val r = runCatching { scanBook(job.origin, e) }
                    r.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    r.getOrNull()?.let { save(thumbs.keyFor(job.origin, e), it) }
                }
            }
        } finally {
            _status.value = null
        }
    }

    /** 책 한 권 검사. 반환: 표시 비트. */
    private suspend fun scanBook(origin: ThumbOrigin, entry: FileEntry): Int {
        val mode = settings.censorScan
        return withSource(origin, entry) { src ->
            val all = ZipCover.listEntries(src)?.let { ZipCover.imagePages(it) } ?: return@withSource 0
            // 빠르게: 고르게 30쪽 (앞 표지·맨 뒤 몇 쪽은 빼고)
            val pages = if (mode == 1 && all.size > 30) {
                val from = minOf(2, all.size - 1)
                val to = maxOf(from, all.size - 3)
                (0 until 30).map { all[from + (to - from) * it / 29] }.distinct()
            } else all
            var mosaicPages = 0
            var strongMosaic = false
            var barPages = 0
            var multiBar = false
            for (p in pages) {
                val bytes = runCatching { ZipCover.extract(src, p) }.getOrNull() ?: continue
                val bmp = ImageCodec.decode(bytes, 1400) ?: continue
                val r = try { CensorDetector.analyze(bmp) } finally { bmp.recycle() }
                if (r.mosaicWindows >= 2) mosaicPages++
                if (r.mosaicWindows >= 3) strongMosaic = true
                if (r.bars >= 1) barPages++
                if (r.bars >= 2) multiBar = true
                val mosaic = strongMosaic || mosaicPages >= 2
                val bar = barPages >= 2 || multiBar
                if (mosaic && bar) break // 둘 다 찾았으면 더 볼 필요 없음
            }
            var f = 0
            if (strongMosaic || mosaicPages >= 2) f = f or MOSAIC
            if (barPages >= 2 || multiBar) f = f or BAR
            f
        }
    }

    private val ftpConns = ConcurrentHashMap<FtpServer, FtpBrowser>()

    private suspend fun <T> withSource(origin: ThumbOrigin, entry: FileEntry, block: (RangeSource) -> T): T {
        val server = origin.server
        if (server != null) return ftpConns.getOrPut(server) { FtpBrowser(server) }.useFile(entry.path, entry.size, block)
        return withContext(Dispatchers.IO) {
            RandomAccessFile(entry.path, "r").use { raf ->
                block(object : RangeSource {
                    override val size: Long = raf.length()
                    override fun read(offset: Long, length: Int): ByteArray {
                        val n = minOf(length.toLong(), size - offset).coerceAtLeast(0).toInt()
                        val buf = ByteArray(n)
                        raf.seek(offset)
                        raf.readFully(buf)
                        return buf
                    }
                })
            }
        }
    }

    companion object {
        const val MOSAIC = 1
        const val BAR = 2

        @Volatile private var instance: CensorScanner? = null
        fun get(context: Context): CensorScanner =
            instance ?: synchronized(this) { instance ?: CensorScanner(context.applicationContext).also { instance = it } }
    }
}
