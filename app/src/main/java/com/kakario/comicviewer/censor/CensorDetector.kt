package com.kakario.comicviewer.censor

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * 만화 한 쪽에서 모자이크·검은 띠·하얀 띠를 찾는다. (외부 서비스 없이 폰에서 계산만)
 *
 *  - 띠·모자이크: 앱에 들어 있는 작은 학습 모델([CensorNet])이 쪽 전체를 보고 찾는다.
 *    "반듯한 네모면 띠" 같은 기준만으로는 칸 틈·줄무늬·머리카락과 구분이 안 됐다.
 *  - 모자이크는 칸이 바둑판처럼 일정한지 재는 계산([mosaic])도 같이 쓴다 (원본 크기에서 정확함).
 */
object CensorDetector {
    /** black·white·mosaic: 있을 가능성 0~1 / mosaicWindows: 바둑판 무늬로 확인된 구역 수 */
    data class PageResult(val mosaicWindows: Int, val black: Float, val white: Float, val mosaic: Float)

    fun analyze(bmp: Bitmap): PageResult {
        val w = bmp.width
        val h = bmp.height
        val g = IntArray(w * h)
        bmp.getPixels(g, 0, w, 0, 0, w, h)
        for (i in g.indices) {
            val c = g[i]
            g[i] = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        }
        return analyzeGray(g, w, h)
    }

    internal fun analyzeGray(g: IntArray, w: Int, h: Int): PageResult {
        val s = CensorNet.LONG.toDouble() / maxOf(w, h)
        val nw = Math.round(w * s).toInt()
        val nh = Math.round(h * s).toInt()
        // 띠지처럼 아주 길거나 작은 그림은 건너뜀
        val p = if (nw < 160 || nh < 160) FloatArray(3) else {
            val o = CensorNet.run(resize(g, w, h, nw, nh), nw, nh)
            FloatArray(3) { peak(o.p[it], o.w, o.h) }
        }
        return PageResult(mosaic(g, w, h), p[0], p[1], p[2])
    }

    /** 가장 높은 칸의 값. 단, 한 칸만 튀는 건 믿지 않게 이웃 칸도 같이 높아야 한다. */
    private fun peak(p: FloatArray, w: Int, h: Int): Float {
        var best = 0f
        for (y in 0 until h) for (x in 0 until w) {
            val v = p[y * w + x]
            if (v <= best) continue
            var n = 0f
            for (dy in -1..1) for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val xx = x + dx
                val yy = y + dy
                if (xx in 0 until w && yy in 0 until h) n = maxOf(n, p[yy * w + xx])
            }
            best = maxOf(best, minOf(v, n))
        }
        return best
    }

    /** 크기 맞추기: 줄일 땐 겹치는 만큼 평균, 키울 땐 사이값. 결과는 -1~1. */
    private fun resize(g: IntArray, w: Int, h: Int, nw: Int, nh: Int): FloatArray {
        val (xi, xw) = weights(w, nw)
        val (yi, yw) = weights(h, nh)
        val out = FloatArray(nw * nh)
        val line = FloatArray(nw)
        // 세로 한 줄씩: 원본 줄을 가로로 줄여 결과 줄에 나눠 더한다
        val need = Array(h) { ArrayList<Long>(2) }
        for (y in 0 until nh) for (k in yw[y].indices) need[yi[y] + k].add((y.toLong() shl 32) or k.toLong())
        for (sy in 0 until h) {
            if (need[sy].isEmpty()) continue
            val r = sy * w
            for (x in 0 until nw) {
                val ws = xw[x]
                var a = 0f
                for (k in ws.indices) a += g[r + xi[x] + k] * ws[k]
                line[x] = a
            }
            for (t in need[sy]) {
                val y = (t shr 32).toInt()
                val wt = yw[y][(t and 0xFFFFFFFFL).toInt()]
                val d = y * nw
                for (x in 0 until nw) out[d + x] += line[x] * wt
            }
        }
        for (i in out.indices) out[i] = out[i] / 127.5f - 1f
        return out
    }

    /** 결과 한 칸이 원본의 어디부터(first) 얼마씩(second) 섞는지. */
    private fun weights(n: Int, m: Int): Pair<IntArray, Array<FloatArray>> {
        val from = IntArray(m)
        val r = n.toDouble() / m
        val ws = Array(m) { i ->
            if (r > 1) {
                val a = i * r
                val b = minOf(n.toDouble(), a + r)
                val f = a.toInt()
                val l = minOf(n - 1, Math.ceil(b).toInt() - 1)
                from[i] = f
                FloatArray(l - f + 1) { k -> ((minOf(b, f + k + 1.0) - maxOf(a, (f + k).toDouble())) / (b - a)).toFloat() }
            } else {
                val c = ((i + 0.5) * r - 0.5).coerceIn(0.0, n - 1.0)
                val f = minOf(c.toInt(), maxOf(0, n - 2))
                from[i] = f
                if (n == 1) floatArrayOf(1f) else floatArrayOf((1 - (c - f)).toFloat(), (c - f).toFloat())
            }
        }
        return from to ws
    }

    // ───────────────────────── 모자이크

    // (창 크기, 이동 간격, 찾을 칸 크기). 칸이 창 안에 3줄 이상 들어가야 함
    private val TIERS = arrayOf(
        Triple(32, 8, 4..10),
        Triple(64, 16, 11..21),
        Triple(128, 32, 22..42),
        Triple(192, 48, 43..64),
    )

    /**
     * 모자이크로 보이는 창(구역) 수.
     * 원본 크기 그대로 본다 — 줄여서 보면 칸 경계가 뭉개져서 놓치기 쉬움.
     */
    internal fun mosaic(g: IntArray, w: Int, h: Int): Int {
        var found = 0
        for ((ws, step, sizes) in TIERS) if (ws <= w && ws <= h) found += mosaicTier(g, w, h, ws, step, sizes)
        return found
    }

    /**
     * 창을 옮길 때마다 처음부터 다시 더하지 않고, 새로 들어온 줄만 더하고 나간 줄만 뺀다.
     *  colSum[x]  = 지금 창 높이만큼의 가로 방향 색 차이 합
     *  rowPref[y] = 그 줄의 세로 방향 색 차이를 왼쪽부터 쌓은 합 (줄은 ws개를 돌려 씀)
     */
    private fun mosaicTier(g: IntArray, w: Int, h: Int, ws: Int, step: Int, sizes: IntRange): Int {
        val colSum = IntArray(w)
        val rowPref = Array(ws) { IntArray(w + 1) }
        val col = IntArray(ws)
        val row = IntArray(ws)
        val sum = IntArray(sizes.last)
        val strong = IntArray(sizes.last)
        var found = 0
        var filled = 0 // 지금까지 더한 줄 수
        var y0 = 0
        while (y0 + ws <= h) {
            for (y in maxOf(0, y0 - step) until y0) addRow(g, w, y, colSum, -1)
            while (filled < y0 + ws) {
                addRow(g, w, filled, colSum, 1)
                val pref = rowPref[filled % ws]
                if (filled > 0) {
                    val r = filled * w
                    var acc = 0
                    for (x in 0 until w) {
                        acc += abs(g[r + x] - g[r + x - w])
                        pref[x + 1] = acc
                    }
                }
                filled++
            }
            var x0 = 0
            while (x0 + ws <= w) {
                for (i in 1 until ws) col[i] = colSum[x0 + i]
                if (maybeGrid(col, ws, sizes.first)) {
                    for (i in 1 until ws) {
                        val pref = rowPref[(y0 + i) % ws]
                        row[i] = pref[x0 + ws] - pref[x0]
                    }
                    if (maybeGrid(row, ws, sizes.first)) {
                        for (b in sizes) {
                            if (gridLike(col, ws, b, sum, strong) && gridLike(row, ws, b, sum, strong)) { found++; break }
                        }
                    }
                }
                x0 += step
            }
            y0 += step
        }
        return found
    }

    private fun addRow(g: IntArray, w: Int, y: Int, colSum: IntArray, sign: Int) {
        val r = y * w
        for (x in 1 until w) colSum[x] += sign * abs(g[r + x] - g[r + x - 1])
    }

    /** 바둑판일 수 없는 창을 값싸게 먼저 거른다 (경계가 3줄도 없거나, 평평한 데가 너무 적음). */
    private fun maybeGrid(prof: IntArray, ws: Int, minB: Int): Boolean {
        var lines = 0
        var busy = 0
        for (i in 1 until ws) {
            if (prof[i] > 5 * ws) lines++
            if (prof[i] >= 8 * ws) busy++
        }
        if (lines < 3) return false
        return busy <= (ws - 1) / minB + 1 + (ws - 1) / 2
    }

    /** 간격 b마다 뚜렷한 경계가 있고 칸 안은 거의 평평한지 (JPEG 잡티는 조금 봐줌). prof는 창 크기로 나누기 전 합. */
    private fun gridLike(prof: IntArray, ws: Int, b: Int, sum: IntArray, strong: IntArray): Boolean {
        for (o in 0 until b) { sum[o] = 0; strong[o] = 0 }
        var total = 0
        var o = 1 % b
        for (i in 1 until ws) {
            val v = prof[i]
            sum[o] += v
            total += v
            if (v > 5 * ws) strong[o]++
            if (++o == b) o = 0
        }
        for (k in 0 until b) {
            if (strong[k] < 3) continue
            // k와 같은 자리(1..ws-1)의 개수
            val n = (ws - 1 - k) / b + (if (k == 0) 0 else 1)
            val others = ws - 1 - n
            if (n < 3 || others == 0) continue
            val lm = sum[k].toFloat() / ws / n
            val om = (total - sum[k]).toFloat() / ws / others
            if (om < 4f && lm > maxOf(8f, om * 3f + 5f) && strong[k] >= n * 0.7f) return true
        }
        return false
    }
}
