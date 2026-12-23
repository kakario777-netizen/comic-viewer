package com.kakario.comicviewer.censor

/**
 * 쪽별 점수를 모아 책 한 권의 표시를 정한다. (안드로이드에 안 기대는 순수 계산)
 *
 * 한 책은 보통 한 가지로만 가려져 있으므로 가장 뚜렷한 하나를 고르고,
 * 둘째 종류는 비슷하게 많이 나올 때만 같이 붙인다.
 */
object CensorJudge {
    const val MOSAIC = 1
    const val BAR = 2
    const val WHITE = 4
    const val ERASE = 8
    const val UNSURE = 16
    private val BIT = intArrayOf(BAR, WHITE, MOSAIC)

    /** 한 쪽의 점수. s = [검은띠, 하얀띠, 모자이크], 0이면 딱 기준선 (로짓 차이) */
    class Page(val page: Int, val s: FloatArray)

    class Verdict(val flags: Int, val pages: List<Int>)

    /** 이 책을 더 볼 필요가 없을 만큼 한 종류로 기울었는지. */
    fun settled(pages: List<Page>, off: FloatArray): Boolean {
        val n = count(pages, off).map { it.size }.sortedDescending()
        return n[0] >= 6 && n[0] >= n[1] * 3
    }

    private fun count(pages: List<Page>, off: FloatArray): Array<ArrayList<Pair<Int, Float>>> {
        val hits = Array(3) { ArrayList<Pair<Int, Float>>() }
        for (p in pages) {
            // 하얀 띠 사이의 검은 틈처럼 한 자리가 두 종류로 잡히므로, 쪽마다 가장 뚜렷한 하나만 센다
            var k = 0
            for (i in 1..2) if (p.s[i] - off[i] > p.s[k] - off[k]) k = i
            val v = p.s[k] - off[k]
            if (v >= 0f) hits[k].add(p.page to v)
        }
        return hits
    }

    fun decide(pages: List<Page>, off: FloatArray): Verdict {
        val hits = count(pages, off)
        // 쪽 수 + 얼마나 뚜렷한지 조금
        val power = FloatArray(3) { k -> hits[k].fold(0f) { a, h -> a + 1f + minOf(h.second, 2f) * 0.5f } }
        val top = power.indices.maxByOrNull { power[it] } ?: 0
        val seen = hits.flatMap { h -> h.map { it.first } }.distinct().sorted()
        if (hits[top].size < 2) return Verdict(if (seen.isEmpty()) 0 else UNSURE, seen.take(8).map { it + 1 })
        var f = BIT[top]
        for (k in 0..2) if (k != top && hits[k].size >= 4 && power[k] >= power[top] * 0.6f) f = f or BIT[k]
        val why = (0..2).filter { f and BIT[it] != 0 }.flatMap { k -> hits[k].map { it.first } }
        return Verdict(f, why.distinct().sorted().take(8).map { it + 1 })
    }

    // ───────── 직접 고친 책으로 기준 맞추기

    /** 직접 넣은 표시와 그 책의 점수. */
    class Lesson(val truth: Int, val pages: List<Page>)

    private val STEPS = floatArrayOf(-1f, -0.5f, 0f, 0.5f, 1f, 1.5f, 2f, 3f)
    const val MIN_LESSONS = 6

    /** 직접 고친 책들이 가장 많이 맞는 기준 이동값. 책이 적으면 그대로. */
    fun learn(lessons: List<Lesson>): FloatArray {
        val best = FloatArray(3)
        if (lessons.size < MIN_LESSONS) return best
        var low = Float.MAX_VALUE
        val o = FloatArray(3)
        for (a in STEPS) for (b in STEPS) for (c in STEPS) {
            o[0] = a; o[1] = b; o[2] = c
            // 몇 권 맞추자고 기준을 멀리 옮기지 않게 이동 자체에도 값을 매김
            var cost = 0.25f * (Math.abs(a) + Math.abs(b) + Math.abs(c))
            for (l in lessons) { cost += loss(l.truth, decide(l.pages, o).flags); if (cost >= low) break }
            if (cost < low) { low = cost; o.copyInto(best) }
        }
        return best
    }

    private fun loss(truth: Int, got: Int): Float {
        val t = truth and (MOSAIC or BAR or WHITE)
        return when {
            got == UNSURE -> if (t == 0 && truth and ERASE != 0) 0f else 0.5f
            got == t -> 0f
            t != 0 && got == 0 -> 0.8f
            t != 0 && got and t == t -> 0.7f // 맞는 것에 하나 더 붙음
            else -> 1f
        }
    }

    // ───────── 저장 모양: "쪽:검은,하얀,모자이크;…" (점수는 10배 정수)

    /** 기준에서 이만큼 아래까지만 남긴다 (기준을 옮겨도 다시 검사하지 않아도 되게). */
    const val KEEP = -1.5f

    fun encode(pages: List<Page>): String = pages.filter { p -> p.s.any { it >= KEEP } }.sortedBy { it.page }
        .joinToString(";") { p -> "${p.page}:" + p.s.joinToString(",") { Math.round(it.coerceIn(-9f, 9f) * 10).toString() } }

    fun decode(t: String): List<Page> = t.split(';').mapNotNull { x ->
        val i = x.indexOf(':')
        if (i <= 0) return@mapNotNull null
        val v = x.substring(i + 1).split(',').mapNotNull { it.toIntOrNull() }
        val n = x.substring(0, i).toIntOrNull()
        if (n == null || v.size != 3) null else Page(n, FloatArray(3) { v[it] / 10f })
    }

    // ───────── 쪽 점수

    /** 한 쪽에 있다고 볼 점수 [검은띠, 하얀띠, 모자이크]. 실제 만화 쪽과 거기 띠를 얹은 쪽으로 맞춘 값 */
    private val HIT = floatArrayOf(0.955f, 0.90f, 0.88f)

    fun score(r: CensorDetector.PageResult): FloatArray = floatArrayOf(
        over(r.black, HIT[0]),
        over(r.white, HIT[1]),
        // 바둑판 계산은 망점 무늬에도 걸리므로 단독으로는 인정하지 않고 학습 모델 점수에 보탬만 준다
        over(r.mosaic, HIT[2]) + (if (r.mosaicWindows >= 8) 2f else if (r.mosaicWindows >= 3) 1f else 0f),
    )

    private fun over(p: Float, t: Float) = logit(p) - logit(t)
    private fun logit(x: Float): Float {
        val v = x.coerceIn(1e-4f, 0.9999f).toDouble()
        return Math.log(v / (1 - v)).toFloat()
    }
}
