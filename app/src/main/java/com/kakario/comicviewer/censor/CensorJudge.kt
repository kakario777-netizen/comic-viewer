package com.kakario.comicviewer.censor

/**
 * 쪽별 점수를 모아 책 한 권의 표시를 정한다. (안드로이드에 안 기대는 순수 계산)
 *
 * 가는 띠는 한 쪽만 봐서는 확실하지 않으므로, 쪽마다 있다/없다로 자르지 않고
 * "이 쪽이 가려진 책의 쪽일 가능성"을 책 전체로 더해서 가장 그럴듯한 하나를 고른다.
 */
object CensorJudge {
    const val MOSAIC = 1
    const val BAR = 2
    const val WHITE = 4
    const val ERASE = 8
    const val UNSURE = 16
    private val BIT = intArrayOf(BAR, WHITE, MOSAIC)

    /** 한 쪽의 점수. s = [검은띠, 하얀띠, 모자이크], 0보다 크면 가림 없는 쪽보다 그럴듯함 (로그 비율) */
    class Page(val page: Int, val s: FloatArray)

    class Verdict(val flags: Int, val pages: List<Int>)

    /** 이 책에 가려진 쪽이 이만큼 섞여 있다고 볼 때의 비율들 (가장 잘 맞는 걸 씀) */
    private val SHARE = doubleArrayOf(0.15, 0.4, 0.7)
    private val SHARE_LONG = doubleArrayOf(0.05, 0.15, 0.4, 0.7)
    /** 이만큼 쌓이면 딱지를 붙인다 / 이만큼이면 '?' */
    private const val SURE = 3.0
    private const val MAYBE = 1.2

    /** 한 자리가 두 종류로 잡히는 일이 많아 쪽마다 가장 뚜렷한 하나만 살린다. */
    private fun best(p: Page, off: FloatArray): Int {
        var k = 0
        for (i in 1..2) if (p.s[i] - off[i] > p.s[k] - off[k]) k = i
        return k
    }

    private fun evidence(pages: List<Page>, off: FloatArray): DoubleArray {
        val share = if (pages.size > 80) SHARE_LONG else SHARE
        val sum = Array(3) { DoubleArray(share.size) }
        for (p in pages) {
            val b = best(p, off)
            for (k in 0..2) {
                var v = p.s[k] - off[k]
                if (k != b) v = minOf(v, 0f)
                val e = Math.exp(v.coerceIn(-4f, 5f).toDouble())
                for (i in share.indices) sum[k][i] += Math.log(1 - share[i] + share[i] * e)
            }
        }
        return DoubleArray(3) { k -> sum[k].max() }
    }

    /** 이 책을 더 볼 필요가 없을 만큼 한 종류로 기울었는지. */
    fun settled(pages: List<Page>, off: FloatArray): Boolean {
        if (pages.size < 12) return false
        val e = evidence(pages, off).sortedDescending()
        return e[0] >= 10 && e[0] >= e[1] + 8
    }

    fun decide(pages: List<Page>, off: FloatArray): Verdict {
        val e = evidence(pages, off)
        val hits = Array(3) { ArrayList<Page>() }
        for (p in pages) { val k = best(p, off); if (p.s[k] - off[k] > 0.5f) hits[k].add(p) }
        fun why(ks: List<Int>) = ks.flatMap { k -> hits[k].sortedByDescending { it.s[k] - off[k] }.take(8) }
            .map { it.page + 1 }.distinct().sorted().take(10)
        val top = (0..2).maxByOrNull { e[it] } ?: 0
        if (e[top] < SURE) return Verdict(if (e[top] >= MAYBE) UNSURE else 0, why(listOf(0, 1, 2)))
        // 한 책은 보통 한 가지로만 가려져 있다. 둘째는 혼자서도 뚜렷하고 쪽수도 비슷할 때만
        val kinds = (0..2).filter { it == top || (e[it] >= SURE * 2 && hits[it].size >= 4 && hits[it].size * 2 >= hits[top].size) }
        return Verdict(kinds.fold(0) { f, k -> f or BIT[k] }, why(kinds))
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

    fun encode(pages: List<Page>): String = pages.sortedBy { it.page }
        .joinToString(";") { p -> "${p.page}:" + p.s.joinToString(",") { Math.round(it.coerceIn(-9f, 9f) * 10).toString() } }

    fun decode(t: String): List<Page> = t.split(';').mapNotNull { x ->
        val i = x.indexOf(':')
        if (i <= 0) return@mapNotNull null
        val v = x.substring(i + 1).split(',').mapNotNull { it.toIntOrNull() }
        val n = x.substring(0, i).toIntOrNull()
        if (n == null || v.size != 3) null else Page(n, FloatArray(3) { v[it] / 10f })
    }

    // ───────── 쪽 점수

    /**
     * 검사기가 낸 6개 값(확대 확인 3 + 훑기 3)을 "가려진 쪽 : 아닌 쪽" 로그 비율 3개로 바꾸는 표.
     * 학습에 안 쓴 실제 만화 쪽 3천여 장(그대로 / 띠·모자이크를 얹은 것)으로 맞춘 값.
     */
    private val MIX = arrayOf(
        floatArrayOf(-0.7476f, 0.4894f, -0.0709f, -0.0220f, 0.2334f, 0.0358f, 0.1227f, 0.5506f, -0.1792f, -0.0162f, 0.1307f, 0.1098f, -0.2073f, 0.1076f, -0.3092f, 0.2708f),
        floatArrayOf(-0.5837f, -0.1122f, 0.4263f, 0.0266f, -0.2201f, 0.2511f, 0.0464f, 0.7682f, -0.2852f, 0.1136f, 0.2216f, 0.3807f, -0.1147f, -0.0817f, 0.0225f, 0.0581f),
        floatArrayOf(0.1676f, 0.3023f, 0.0356f, 0.6259f, -0.7100f, -0.4938f, 0.9485f, 0.2160f, -0.4078f, 0.1633f, 0.0004f, -0.2098f, 0.3212f, 0.3984f, -0.2785f, 0.5594f),
    )

    fun score(raw: FloatArray): FloatArray {
        val a = FloatArray(3) { raw[it].coerceIn(-6f, 8f) }
        val b = FloatArray(3) { raw[it + 3].coerceIn(-5f, 5f) }
        val x = FloatArray(16)
        x[0] = 1f
        for (i in 0..2) {
            x[1 + i] = a[i]
            x[4 + i] = maxOf(a[i], 0f)
            x[7 + i] = maxOf(a[i] - 2.5f, 0f)
            x[10 + i] = b[i]
            x[13 + i] = maxOf(b[i] - 1f, 0f)
        }
        return FloatArray(3) { k -> var t = 0f; for (i in x.indices) t += x[i] * MIX[k][i]; t }
    }
}
