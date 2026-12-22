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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.joinAll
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
    private val file = File(context.filesDir, "censor-v4.tsv").also { // v4: 학습 모델로 바뀌어 다시 검사
        File(context.filesDir, "censor-v1.tsv").delete()
        File(context.filesDir, "censor-v2.tsv").delete()
        File(context.filesDir, "censor-v3.tsv").delete()
    }
    /** 책 키 → "비트|근거 쪽" (예: "2|12,15") */
    private val results = ConcurrentHashMap<String, String>().apply {
        runCatching {
            file.takeIf { it.exists() }?.forEachLine { line ->
                val i = line.lastIndexOf('\t')
                if (i > 0) put(line.substring(0, i), line.substring(i + 1))
            }
        }
    }

    private fun bits(v: String?): Int? = v?.substringBefore('|')?.toIntOrNull()

    /** 자동 검사가 가림을 찾은 쪽 번호들 (1부터, 직접 확인용). */
    fun evidence(origin: ThumbOrigin, entry: FileEntry): String =
        results[thumbs.keyFor(origin, entry)]?.substringAfter('|', "")?.replace(",", ", ") ?: ""

    private val _version = MutableStateFlow(0)
    /** 결과가 바뀔 때마다 올라감 (책장 다시 그리기용) */
    val version: StateFlow<Int> = _version

    // ───────── 직접 넣은 표시 (가장 우선, 자동 검사는 건너뜀)
    private val manualFile = File(context.filesDir, "censor-manual.tsv")
    private val manual = ConcurrentHashMap<String, Int>().apply {
        runCatching {
            manualFile.takeIf { it.exists() }?.forEachLine { line ->
                val i = line.lastIndexOf('\t')
                if (i > 0) line.substring(i + 1).toIntOrNull()?.let { put(line.substring(0, i), it) }
            }
        }
    }

    private fun manualKey(origin: ThumbOrigin, entry: FileEntry) = "${origin.tag}|${entry.path}|${entry.size}"

    fun isManual(origin: ThumbOrigin, entry: FileEntry) = manual.containsKey(manualKey(origin, entry))

    /** 직접 표시하기. null이면 직접 표시를 지우고 자동 검사 결과로 되돌림. */
    fun setManual(origin: ThumbOrigin, entry: FileEntry, flags: Int?) {
        val k = manualKey(origin, entry)
        if (flags == null) manual.remove(k) else manual[k] = flags
        synchronized(this) {
            runCatching { manualFile.writeText(manual.entries.joinToString("") { "${it.key}\t${it.value}\n" }) }
        }
        _version.value++
    }

    /** null = 아직 검사 안 함. 비트: MOSAIC, BAR, WHITE. 직접 넣은 표시가 있으면 그게 먼저. */
    fun flags(origin: ThumbOrigin, entry: FileEntry): Int? =
        manual[manualKey(origin, entry)] ?: bits(results[thumbs.keyFor(origin, entry)])

    fun autoFlags(origin: ThumbOrigin, entry: FileEntry): Int? = bits(results[thumbs.keyFor(origin, entry)])

    private fun save(key: String, r: Found) {
        val v = "${r.flags}|${r.pages.joinToString(",")}"
        results[key] = v
        synchronized(this) { runCatching { file.appendText("$key\t$v\n") } }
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

    /** 표지 딱지 위치 (0 오른쪽 위, 1 왼쪽 위, 2 왼쪽 아래) */
    val badgeCorner = MutableStateFlow(settings.censorBadgeCorner)

    fun setBadgeCorner(c: Int) {
        settings.censorBadgeCorner = c
        badgeCorner.value = c
    }

    // ───────── 차례 (한 번에 한 폴더)
    /** files: 이 폴더 책 이름과 상태 (0 대기, 1 검사 중, 2 끝) */
    data class Status(
        val label: String,
        val done: Int,
        val total: Int,
        val waiting: Int,
        val currentFile: String = "",
        val page: Int = 0,
        val pageTotal: Int = 0,
        val files: List<Pair<String, Int>> = emptyList(),
        val waitingLabels: List<String> = emptyList(),
    )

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

    @Volatile private var skipBook = false

    /** 지금 검사 중인 책만 건너뛰기. */
    fun skipCurrent() { skipBook = true }

    private fun publish(job: FolderJob, i: Int, page: Int = 0, pageTotal: Int = 0) {
        // 같은 책 안에서는 쪽 수만 바꾼다 (책이 천 권 넘으면 목록을 매번 새로 만드는 것도 느림)
        val cur = _status.value
        if (page > 0 && cur != null && cur.label == job.label && cur.done == i) {
            _status.value = cur.copy(page = page, pageTotal = pageTotal)
            return
        }
        val waiting = synchronized(this) { queue.map { it.label } }
        _status.value = Status(
            label = job.label, done = i, total = job.zips.size, waiting = waiting.size,
            currentFile = job.zips.getOrNull(i)?.name ?: "",
            page = page, pageTotal = pageTotal,
            files = job.zips.mapIndexed { k, e -> e.name to (if (k < i) 2 else if (k == i) 1 else 0) },
            waitingLabels = waiting,
        )
    }

    private suspend fun run() {
        try {
            while (true) {
                val job = next() ?: break
                for ((i, e) in job.zips.withIndex()) {
                    if (!coroutineContext.isActive) return
                    if (settings.censorScan == 0) { stopAll(); return }
                    publish(job, i)
                    thumbs.paused.first { !it } // 만화 보는 중엔 쉼
                    if (flags(job.origin, e) != null) continue // 검사했거나 직접 넣은 책은 패스
                    skipBook = false
                    val r = runCatching { scanBook(job.origin, e) { p, t -> publish(job, i, p, t) } }
                    if (skipBook) { skipBook = false; continue } // 건너뛴 책은 결과 저장 안 함
                    r.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    // 검사하는 사이에 직접 넣었으면 자동 결과는 버림
                    if (!isManual(job.origin, e)) r.getOrNull()?.let { save(thumbs.keyFor(job.origin, e), it) }
                }
            }
        } finally {
            _status.value = null
        }
    }

    /** 책 한 권을 검사하면서 모으는 것 (일꾼 여럿이 같이 씀 → 잠그고 고침). */
    private class Tally(val total: Int, val fast: Boolean) {
        var plan = 0
        var done = 0
        var failed = 0
        // 종류(검은띠·하얀띠·모자이크)별: 찾은 쪽, 그중 아주 확실한 쪽 수
        private val hits = Array(3) { ArrayList<Int>() }
        private val sure = IntArray(3)
        private val todo = java.util.ArrayDeque<Int>()
        private val seen = HashSet<Int>()
        private var extra = 0
        private var foundAt = -1

        init {
            if (fast && total > FAST_PAGES) {
                // 고르게 고른 쪽을 듬성듬성 → 촘촘히 순서로 (있는 책은 일찍 찾고 끝내려고)
                val from = 2
                val to = total - 3
                val picks = (0 until FAST_PAGES).map { from + ((to - from).toLong() * it / (FAST_PAGES - 1)).toInt() }
                for (gap in 0 until 5) for (i in gap until picks.size step 5) add(picks[i])
            } else {
                for (i in 0 until total) add(i)
            }
        }

        private fun add(i: Int) {
            if (i in 0 until total && seen.add(i)) { todo.addLast(i); plan++ }
        }

        @Synchronized fun next(): Int? {
            // 이미 확실히 찾았으면 다른 종류가 더 있는지 조금만 더 보고 끝 (빠르게일 때)
            if (fast && foundAt >= 0 && done - foundAt >= 8) return null
            return todo.pollFirst()
        }

        @Synchronized fun fail() { done++; failed++ }

        @Synchronized fun put(page: Int, r: CensorDetector.PageResult?) {
            done++
            if (r == null) return
            // 기준값보다 얼마나 높은지로 비교 (종류마다 점수 분포가 다름)
            val m = floatArrayOf(
                over(r.black, HIT[0]), over(r.white, HIT[1]),
                when {
                    r.mosaicWindows >= 8 -> 9f          // 바둑판 무늬가 넓게 확인됨
                    r.mosaicWindows >= 3 -> 0.5f
                    else -> over(r.mosaic, HIT[2])
                },
            )
            // 하얀 띠 사이 검은 틈(또는 반대)이 같이 잡히므로 한 쪽에서는 더 뚜렷한 색 하나만 인정
            if (m[0] >= m[1]) m[1] = -9f else m[0] = -9f
            for (k in 0..2) if (m[k] >= 0) {
                hits[k].add(page)
                if (m[k] >= SURE) sure[k]++
            }
            val f = flags()
            if (f and UNSURE.inv() != 0 && foundAt < 0) foundAt = done
            // 의심되는 쪽이 나오면 바로 앞뒤 쪽을 먼저 본다 (같은 장면이 이어지니까)
            if (fast && f and UNSURE.inv() == 0 && m.any { it >= 0 }) {
                for (n in intArrayOf(page + 1, page - 1)) {
                    if (extra < 16 && n in 0 until total && seen.add(n)) { todo.addFirst(n); plan++; extra++ }
                }
            }
        }

        private fun over(p: Float, t: Float): Float {
            fun logit(x: Float) = Math.log(x.coerceIn(1e-4f, 0.9999f) / (1.0 - x.coerceIn(1e-4f, 0.9999f))).toFloat()
            return logit(p) - logit(t)
        }

        private fun solid(k: Int) = hits[k].size >= 3 || sure[k] >= 1

        @Synchronized fun flags(): Int {
            var f = 0
            if (solid(2)) f = f or MOSAIC
            // 두 색이 다 나왔어도 한쪽이 훨씬 적으면 잘못 본 것으로 봄
            if (solid(0) && hits[0].size * 3 > hits[1].size) f = f or BAR
            if (solid(1) && hits[1].size * 3 > hits[0].size) f = f or WHITE
            // 확실하진 않은데 의심되는 쪽이 있으면 '노모'라고 단정하지 않는다
            if (f == 0 && hits.any { it.isNotEmpty() }) f = UNSURE
            return f
        }

        /** 근거가 된 쪽 번호 (1부터, 많으면 앞의 8개). */
        @Synchronized fun pages(): List<Int> = hits.flatMap { it }.distinct().sorted().take(8).map { it + 1 }
    }

    private class Found(val flags: Int, val pages: List<Int>)

    /**
     * 책 한 권 검사. 반환: 표시 비트, 제대로 못 읽었으면 null (결과로 남기지 않고 다음에 다시).
     * 일꾼 [WORKERS]개가 각자 연결로 받으면서 바로 검사한다.
     */
    private suspend fun scanBook(origin: ThumbOrigin, entry: FileEntry, onPage: (Int, Int) -> Unit): Found? = coroutineScope {
        val me = coroutineContext[Job]
        val pages = withSource(origin, entry, 0) { src -> ZipCover.listEntries(src)?.let { ZipCover.imagePages(it) } }
        if (pages.isNullOrEmpty()) return@coroutineScope null
        val tally = Tally(pages.size, fast = settings.censorScan == 1)
        fun stop() = me?.isActive == false || skipBook || isManual(origin, entry)

        (0 until minOf(WORKERS, pages.size)).map { slot ->
            launch {
                var retry: Int? = null
                var tries = 0
                while (tries < 2) {
                    try {
                        withSource(origin, entry, slot) { src ->
                            while (!stop()) {
                                // 만화 보는 중엔 쪽 사이에서도 바로 쉼 (보는 속도를 안 뺏게)
                                if (thumbs.paused.value) { Thread.sleep(300); continue }
                                val i = retry ?: tally.next() ?: break
                                retry = i
                                val bytes = ZipCover.extract(src, pages[i])
                                retry = null
                                // 모자이크 칸이 뭉개지지 않게 웬만하면 원본 크기 그대로 (아주 큰 그림만 절반)
                                val r = runCatching {
                                    bytes?.let { ImageCodec.decode(it, 1700) }?.let { bmp ->
                                        try { CensorDetector.analyze(bmp) } finally { bmp.recycle() }
                                    }
                                }.getOrNull()
                                tally.put(i, r)
                                onPage(tally.done, tally.plan)
                            }
                        }
                        break
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        tries++ // 연결이 끊김 → 그 쪽부터 한 번 더
                    }
                }
                if (retry != null) tally.fail()
            }
        }.joinAll()

        val f = tally.flags()
        // 끝까지 못 봤는데 아무것도 못 찾았으면 '노모'라고 하지 않는다
        val incomplete = tally.next() != null || tally.done == tally.failed
        if ((f == 0 || f == UNSURE) && incomplete) null else Found(f, tally.pages())
    }

    private val ftpConns = ConcurrentHashMap<String, FtpBrowser>()

    private suspend fun <T> withSource(origin: ThumbOrigin, entry: FileEntry, slot: Int, block: (RangeSource) -> T): T {
        val server = origin.server
        if (server != null) {
            return ftpConns.getOrPut("$slot|${server.hashCode()}") { FtpBrowser(server) }.useFile(entry.path, entry.size, block)
        }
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
        /** 동시에 받아서 검사하는 수 */
        private const val WORKERS = 3
        /** '빠르게'에서 골라 보는 쪽 수 */
        private const val FAST_PAGES = 40

        const val MOSAIC = 1
        const val BAR = 2
        const val WHITE = 4
        const val ERASE = 8
        /** 의심되는 쪽은 있는데 확실하지 않음 → 표지에 '?' */
        const val UNSURE = 16

        /** 한 쪽에 있다고 볼 점수 [검은띠, 하얀띠, 모자이크]. 실제 만화 쪽과 거기 띠를 얹은 쪽 수천 장으로 맞춘 값 */
        private val HIT = floatArrayOf(0.96f, 0.92f, 0.92f)
        /** 기준보다 이만큼(로짓) 높으면 한 쪽만으로도 인정 */
        private const val SURE = 1.3f

        @Volatile private var instance: CensorScanner? = null
        fun get(context: Context): CensorScanner =
            instance ?: synchronized(this) { instance ?: CensorScanner(context.applicationContext).also { instance = it } }
    }
}
