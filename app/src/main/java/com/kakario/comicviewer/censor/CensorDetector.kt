package com.kakario.comicviewer.censor

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * 만화 한 쪽에서 모자이크·검은 띠·하얀 띠를 찾는다. (외부 서비스 없이 폰에서 계산만)
 *
 * 가는 띠는 선이 빽빽한 자리에 붙어 있어서 줄인 그림만 봐서는 구분이 안 된다.
 *  1단계: 쪽 전체를 훑어 의심되는 자리를 넉넉히 고르고
 *  2단계: 그 자리만 확대해 더 꼼꼼한 모델로 무엇인지 가린다.
 */
object CensorDetector {
    /** 1단계가 보는 긴 변 크기 / 2단계가 조각을 떼는 긴 변 크기 */
    private const val FIND = 1280
    private const val ZOOM = 1920
    private const val CROP = 96
    /** 종류마다 확대해 볼 자리 수 (가는 하얀 띠가 훑기에서 제일 잘 빠져서 넉넉히) */
    private val TOP = intArrayOf(18, 30, 6)

    fun analyze(bmp: Bitmap): FloatArray {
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

    /** [검은띠, 하얀띠, 모자이크]: 확대해 본 자리 중 가장 높은 (그 종류 − 그냥 그림) 점수 3개, 훑을 때 가장 높은 점수 3개 */
    internal fun analyzeGray(g: IntArray, w: Int, h: Int): FloatArray {
        val best = FloatArray(6) { -9f }
        val long = maxOf(w, h)
        fun fit(v: Int, to: Int) = Math.round(v.toDouble() * to / long).toInt()
        val fw = fit(w, FIND)
        val fh = fit(h, FIND)
        if (fw < 160 || fh < 160) return best // 띠지처럼 아주 길거나 작은 그림은 건너뜀
        val o = CensorNet.finder.run(resize(g, w, h, fw, fh), fw, fh)
        for (k in 0..2) best[3 + k] = o.p[k].max()
        val zw = fit(w, ZOOM)
        val zh = fit(h, ZOOM)
        val zoom = resize(g, w, h, zw, zh)
        val scale = 8.0 * ZOOM / FIND
        for (c in spots(o)) {
            val x0 = Math.round((c % o.w + 0.5) * scale).toInt() - CROP / 2
            val y0 = Math.round((c / o.w + 0.5) * scale).toInt() - CROP / 2
            val crop = FloatArray(CROP * CROP) { i ->
                val x = x0 + i % CROP
                val y = y0 + i / CROP
                if (x in 0 until zw && y in 0 until zh) zoom[y * zw + x] else 1f
            }
            val r = CensorNet.checker.run(crop, CROP, CROP)
            val m = FloatArray(4) { k -> r.p[k].sum() / r.p[k].size }
            for (k in 0..2) best[k] = maxOf(best[k], m[k + 1] - m[0])
        }
        return best
    }

    /** 의심 점수가 주변(2칸)에서 가장 높은 자리들 (칸 번호). */
    private fun spots(o: CensorNet.Out): List<Int> {
        val out = ArrayList<Int>()
        for (k in 0..2) {
            val p = o.p[k]
            val tops = ArrayList<Int>()
            for (y in 0 until o.h) for (x in 0 until o.w) {
                val v = p[y * o.w + x]
                var top = true
                near@ for (yy in maxOf(0, y - 2)..minOf(o.h - 1, y + 2)) for (xx in maxOf(0, x - 2)..minOf(o.w - 1, x + 2)) {
                    if (p[yy * o.w + xx] > v) { top = false; break@near }
                }
                if (top) tops.add(y * o.w + x)
            }
            tops.sortByDescending { p[it] }
            for (c in tops.take(TOP[k])) {
                if (out.none { maxOf(abs(it % o.w - c % o.w), abs(it / o.w - c / o.w)) <= 2 }) out.add(c)
            }
        }
        return out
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
}
