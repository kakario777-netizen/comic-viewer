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
 * 결과는 책장 표지 오른쪽 위에 (유모)·(띠가림)으로 표시.
 */
class CensorScanner private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val settings = SettingsStore(context)
    private val thumbs = ThumbnailLoader.get(context)

    // ───────── 결과 저장 (책 키 → 표시 비트)
    private val file = File(context.filesDir, "censor-v7.tsv").also { // v7: 띠 색 구분 없앰 + 화질 낮은 파일·일러스트까지 학습한 모델
        for (v in 1..6) File(context.filesDir, "censor-v$v.tsv").delete()
    }

    /** 쪽별 점수(기준을 바꿔도 다시 검사하지 않게)와 그걸로 정한 표시. early = 중간에 끝낸 검사 */
    private class Scored(val early: Boolean, val text: String) {
        @Volatile var verdict: CensorJudge.Verdict? = null
        val line get() = (if (early) "e|" else "a|") + text
    }

    private fun parse(v: String) = Scored(v.startsWith("e|"), v.substringAfter('|', ""))

    private fun loadMap(f: File) = ConcurrentHashMap<String, Scored>().apply {
        runCatching {
            f.takeIf { it.exists() }?.forEachLine { line ->
                val i = line.lastIndexOf('\t')
                if (i > 0) put(line.substring(0, i), parse(line.substring(i + 1)))
            }
        }
    }

    private val results = loadMap(file)

    // ───────── 직접 고친 책의 점수 → 기준 맞추기
    private val learnFile = File(context.filesDir, "censor-learn-v7.tsv").also {
        for (n in arrayOf("censor-learn.tsv", "censor-learn-v6.tsv")) File(context.filesDir, n).delete()
    }
    private val learned = loadMap(learnFile)
    @Volatile private var offset = FloatArray(CensorJudge.KINDS)

    /** 기준 맞추기에 쓰인 책 수 */
    val lessonCount: Int get() = learned.keys.count { manual.containsKey(it) }

    private fun relearn() {
        val o = CensorJudge.learn(learned.mapNotNull { (k, v) -> manual[k]?.let { CensorJudge.Lesson(it, CensorJudge.decode(v.text)) } })
        if (!o.contentEquals(offset)) {
            offset = o
            for (r in results.values) r.verdict = null
        }
        _version.value++
    }

    private fun saveLesson(mk: String, r: Scored) {
        learned[mk] = r
        synchronized(this) { runCatching { learnFile.appendText("$mk\t${r.line}\n") } }
    }

    private fun verdict(key: String): CensorJudge.Verdict? {
        val r = results[key] ?: return null
        val v = r.verdict ?: CensorJudge.decide(CensorJudge.decode(r.text), offset).also { r.verdict = it }
        // 일찍 끝낸 검사인데 기준이 바뀌어 근거가 모자라지면 '아직 검사 안 함'으로 본다
        return if (r.early && (v.flags == 0 || v.flags == UNSURE)) null else v
    }

    /** 자동 검사가 가림을 찾은 쪽 번호들 (1부터, 직접 확인용). */
    fun evidence(origin: ThumbOrigin, entry: FileEntry): String =
        verdict(thumbs.keyFor(origin, entry))?.pages?.joinToString(", ") ?: ""

    /** 정확도 확인용 기록: 책 이름·주소 없이 직접 넣은 표시와 점수만. */
    fun report(): String = buildString {
        append("comic-viewer censor report v7\toffset ${offset.joinToString(",")}\n")
        for ((k, v) in learned) manual[k]?.let {
            append("$it\t${CensorJudge.decide(CensorJudge.decode(v.text), offset).flags}\t${v.line}\n")
        }
    }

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
        val r = results[thumbs.keyFor(origin, entry)]
        scope.launch {
            if (flags != null && r != null && !learned.containsKey(k)) saveLesson(k, r)
            relearn()
        }
    }

    init { scope.launch { relearn() } }

    /** null = 아직 검사 안 함. 비트: MOSAIC, BAR(띠가림). 직접 넣은 표시가 있으면 그게 먼저. */
    fun flags(origin: ThumbOrigin, entry: FileEntry): Int? =
        manual[manualKey(origin, entry)]?.let { CensorJudge.modern(it) } ?: verdict(thumbs.keyFor(origin, entry))?.flags

    fun autoFlags(origin: ThumbOrigin, entry: FileEntry): Int? = verdict(thumbs.keyFor(origin, entry))?.flags

    private fun save(key: String, r: Scored) {
        results[key] = r
        synchronized(this) { runCatching { file.appendText("$key\t${r.line}\n") } }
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
        val books = zips.filter { it.isComicArchive }
        // 직접 넣은 책도 표시는 그대로 두고 점수만 재서 기준 맞추는 데 쓴다 (맨 나중에, 정해진 수만큼만)
        val lessons = books.filter { needsLesson(origin, it) }.take((MAX_LESSONS - learned.size).coerceAtLeast(0))
        val need = books.filter { flags(origin, it) == null } + lessons
        if (need.isEmpty()) return
        queue.removeAll { it.origin == origin && it.path == path }
        queue.addLast(FolderJob(origin, path, label, need))
        if (worker?.isActive != true) worker = scope.launch { run() }
    }

    private fun needsLesson(origin: ThumbOrigin, e: FileEntry) =
        manualKey(origin, e).let { manual.containsKey(it) && !learned.containsKey(it) }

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
                    if (flags(job.origin, e) != null && !needsLesson(job.origin, e)) continue // 이미 검사한 책은 패스
                    skipBook = false
                    val r = runCatching { scanBook(job.origin, e) { p, t -> publish(job, i, p, t) } }
                    if (skipBook) { skipBook = false; continue } // 건너뛴 책은 결과 저장 안 함
                    r.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
                    r.getOrNull()?.let {
                        save(thumbs.keyFor(job.origin, e), it)
                        if (isManual(job.origin, e)) { saveLesson(manualKey(job.origin, e), it); relearn() }
                    }
                }
            }
        } finally {
            _status.value = null
        }
    }

    /** 책 한 권을 검사하면서 모으는 것 (일꾼 여럿이 같이 씀 → 잠그고 고침). */
    private class Tally(val total: Int, val fast: Boolean, val offset: FloatArray) {
        var plan = 0
        var done = 0
        var failed = 0
        private val scores = ArrayList<CensorJudge.Page>()
        private val todo = java.util.ArrayDeque<Int>()
        private val seen = HashSet<Int>()
        private var extra = 0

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
            // 한 종류로 확실히 기울었으면 끝 (빠르게일 때). 두세 쪽만 보고 끝내면 잘못 본 쪽에 끌려간다
            if (fast && CensorJudge.settled(scores, offset)) return null
            return todo.pollFirst()
        }

        @Synchronized fun fail() { done++; failed++ }

        @Synchronized fun put(page: Int, r: FloatArray?) {
            done++
            if (r == null) return
            val s = CensorJudge.score(r)
            scores.add(CensorJudge.Page(page, s))
            // 의심되는 쪽이 나오면 바로 앞뒤 쪽도 본다 (같은 장면이 이어지니까)
            if (fast && s.indices.any { s[it] - offset[it] >= 1.5f }) {
                for (n in intArrayOf(page + 1, page - 1)) {
                    if (extra < 16 && n in 0 until total && seen.add(n)) { todo.addFirst(n); plan++; extra++ }
                }
            }
        }

        @Synchronized fun result() = Scored(early = todo.isNotEmpty(), CensorJudge.encode(scores))
        @Synchronized fun flags() = CensorJudge.decide(scores, offset).flags
    }

    /**
     * 책 한 권 검사. 반환: 표시 비트, 제대로 못 읽었으면 null (결과로 남기지 않고 다음에 다시).
     * 일꾼 [WORKERS]개가 각자 연결로 받으면서 바로 검사한다.
     */
    private suspend fun scanBook(origin: ThumbOrigin, entry: FileEntry, onPage: (Int, Int) -> Unit): Scored? = coroutineScope {
        val me = coroutineContext[Job]
        val pages = withSource(origin, entry, 0) { src -> ZipCover.listEntries(src)?.let { ZipCover.imagePages(it) } }
        if (pages.isNullOrEmpty()) return@coroutineScope null
        val tally = Tally(pages.size, fast = settings.censorScan == 1, offset = offset)
        fun stop() = me?.isActive == false || skipBook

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
        if ((f == 0 || f == UNSURE) && incomplete) null else tally.result()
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

        /** 기준 맞추기에 쓰는, 직접 고친 책의 최대 수 */
        private const val MAX_LESSONS = 60

        const val MOSAIC = CensorJudge.MOSAIC
        const val BAR = CensorJudge.BAR
        const val ERASE = CensorJudge.ERASE
        /** 의심되는 쪽은 있는데 확실하지 않음 → 표지에 '?' */
        const val UNSURE = CensorJudge.UNSURE

        @Volatile private var instance: CensorScanner? = null
        fun get(context: Context): CensorScanner =
            instance ?: synchronized(this) { instance ?: CensorScanner(context.applicationContext).also { instance = it } }
    }
}
