package com.kakario.comicviewer.censor

import android.graphics.Bitmap
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 만화 한 쪽에서 모자이크(네모 칸)와 검은 띠를 찾는다. (AI 없이 폰에서 이미지 계산만)
 *
 * 모자이크: 같은 크기 네모 칸이 바둑판처럼 줄지어 있다 → 칸 경계(일정 간격)에서만 색이 바뀌고 칸 안은 평평하다.
 * 검은 띠: 테두리가 반듯한 새까만 막대(기울어져도 됨) — 주변은 그림인데 그 부분만 꽉 채워 칠해진 것.
 */
object CensorDetector {
    /** erases: 막대 모양이 아닌 넓은 면을 검게/하얗게 칠해 지운 것 */
    data class PageResult(val mosaicWindows: Int, val bars: Int, val whiteBars: Int, val erases: Int)

    fun analyze(bmp: Bitmap): PageResult {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val g = IntArray(w * h)
        for (i in px.indices) {
            val c = px[i]
            g[i] = (((c shr 16) and 0xFF) * 299 + ((c shr 8) and 0xFF) * 587 + (c and 0xFF) * 114) / 1000
        }
        val whites = bars(g, w, h, white = true)
        // 하얀 띠가 여러 줄 반복되면 그 사이 검은 틈도 막대처럼 보인다 → 하얀 띠 곁의 검은 막대는 하얀 띠로 봄
        val blacks = bars(g, w, h, white = false).filter { b ->
            b.kind != 1 || whites.none { wt -> wt.kind == 1 && parallel(b, wt) }
        }
        return PageResult(
            mosaic(g, w, h),
            blacks.count { it.kind == 1 },
            whites.count { it.kind == 1 },
            blacks.count { it.kind == 2 } + whites.count { it.kind == 2 },
        )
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
    private fun mosaic(g: IntArray, w: Int, h: Int): Int {
        var found = 0
        for ((ws, step, sizes) in TIERS) {
            if (ws > w || ws > h) continue
            val col = FloatArray(ws)
            val row = FloatArray(ws)
            var y0 = 0
            while (y0 + ws <= h) {
                var x0 = 0
                while (x0 + ws <= w) {
                    java.util.Arrays.fill(col, 0f)
                    var any = 0
                    for (yy in 0 until ws) {
                        val r = (y0 + yy) * w + x0
                        var rs = 0
                        for (xx in 0 until ws) {
                            if (xx > 0) col[xx] += abs(g[r + xx] - g[r + xx - 1]).toFloat()
                            if (yy > 0) rs += abs(g[r + xx] - g[r + xx - w])
                        }
                        row[yy] = rs.toFloat() / ws
                        any += rs
                    }
                    if (any > 0) {
                        for (i in 0 until ws) col[i] /= ws
                        for (b in sizes) {
                            if (ws / b < 3) continue
                            if (gridLike(col, ws, b) && gridLike(row, ws, b)) { found++; break }
                        }
                    }
                    x0 += step
                }
                y0 += step
            }
        }
        return found
    }

    /** 간격 b마다 뚜렷한 경계가 있고 칸 안은 거의 평평한지 (JPEG 잡티는 조금 봐줌). */
    private fun gridLike(prof: FloatArray, ws: Int, b: Int): Boolean {
        for (o in 0 until b) {
            var lineSum = 0f; var lineN = 0; var strong = 0
            var otherSum = 0f; var otherN = 0
            for (i in 1 until ws) {
                val v = prof[i]
                if (i % b == o) {
                    lineSum += v; lineN++
                    if (v > 5f) strong++
                } else {
                    otherSum += v; otherN++
                }
            }
            if (lineN < 3 || otherN == 0) continue
            val lm = lineSum / lineN
            val om = otherSum / otherN
            if (om < 4f && lm > maxOf(8f, om * 3f + 5f) && strong >= lineN * 0.7f) return true
        }
        return false
    }

    // ───────────────────────── 검은 띠 · 하얀 띠 · 지움

    /** 덩어리 하나의 모양 정보 (기울어진 사각형으로 본 것). */
    private class Shape(
        val kind: Int,        // 1 띠(가늘고 긴 막대) / 2 지움(넓은 면)
        val strict: Boolean,  // 혼자서도 확실한지 (아니면 나란히 여러 개일 때만 인정)
        val cx: Double, val cy: Double,
        val angle: Double,    // 긴 축 방향 (라디안, 0~π)
        val minor: Double,    // 두께
        val major: Double,    // 길이
    )

    /**
     * 반환: 찾은 띠·지움 모양들. 긴 변 1600px 정도로 줄여서 본다.
     * 하얀 띠는 여러 줄이 나란히 반복되는 경우가 많아서, 혼자로는 애매해도 비슷한 방향·두께로 나란히 2개 이상이면 띠로 인정.
     */
    private fun bars(g0: IntArray, w0: Int, h0: Int, white: Boolean): List<Shape> {
        val s = maxOf(1, (maxOf(w0, h0) + 1599) / 1600)
        val w = w0 / s
        val h = h0 / s
        if (w < 50 || h < 50) return emptyList()
        val g = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) g[y * w + x] = g0[(y * s) * w0 + x * s]
        val mask = BooleanArray(w * h) { if (white) g[it] > 232 else g[it] < 45 } // 띠 색 칸
        val seen = BooleanArray(w * h)
        val total = w * h
        val minArea = (total * 0.00012).toInt().coerceAtLeast(30)
        val maxArea = (total * 0.06).toInt()
        val stack = IntArray(total)
        val compX = IntArray(maxArea + 1)
        val compY = IntArray(maxArea + 1)
        val shapes = ArrayList<Shape>()
        for (start in 0 until total) {
            if (!mask[start] || seen[start]) continue
            var sp = 0
            stack[sp++] = start
            seen[start] = true
            var n = 0
            var tooBig = false
            var touchesEdge = false
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % w
                val y = p / w
                if (n <= maxArea) { compX[n] = x; compY[n] = y } else tooBig = true
                n++
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) touchesEdge = true
                if (x > 0) { val q = p - 1; if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                if (x < w - 1) { val q = p + 1; if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                if (y > 0) { val q = p - w; if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                if (y < h - 1) { val q = p + w; if (mask[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
            }
            if (tooBig || touchesEdge || n < minArea) continue
            shape(compX, compY, n, w, h, g, mask, white)?.let { shapes += it }
        }
        // 혼자 확실한 것 + 나란히 반복되는 띠 (좌표는 원본 크기로 맞춰 돌려줌)
        val out = ArrayList<Shape>()
        for ((i, a) in shapes.withIndex()) {
            val keep = when {
                a.kind == 2 -> a.strict
                a.strict -> true
                else -> shapes.withIndex().any { (j, b) -> j != i && b.kind == 1 && parallel(a, b) }
            }
            if (keep) out += Shape(a.kind, a.strict, a.cx * s, a.cy * s, a.angle, a.minor * s, a.major * s)
        }
        return out
    }

    /** 비슷한 방향·두께로 가까이 나란히 있는지. */
    private fun parallel(a: Shape, b: Shape): Boolean {
        var d = abs(a.angle - b.angle)
        if (d > Math.PI / 2) d = Math.PI - d
        if (d > Math.toRadians(12.0)) return false
        val tr = if (a.minor > b.minor) a.minor / b.minor else b.minor / a.minor
        if (tr > 2.2) return false
        val dist = sqrt((a.cx - b.cx) * (a.cx - b.cx) + (a.cy - b.cy) * (a.cy - b.cy))
        return dist < maxOf(a.major, b.major) * 1.2 + (a.minor + b.minor) * 3
    }

    private fun shape(
        xs: IntArray, ys: IntArray, n: Int, w: Int, h: Int, g: IntArray, mask: BooleanArray, white: Boolean,
    ): Shape? {
        // 방향(기울기): 좌표의 분산으로 긴 축 찾기
        var mx = 0.0; var my = 0.0
        for (i in 0 until n) { mx += xs[i]; my += ys[i] }
        mx /= n; my /= n
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (i in 0 until n) {
            val ax = xs[i] - mx; val ay = ys[i] - my
            sxx += ax * ax; syy += ay * ay; sxy += ax * ay
        }
        val tr = sxx + syy
        val det = sxx * syy - sxy * sxy
        val l1 = tr / 2 + sqrt(maxOf(0.0, tr * tr / 4 - det))
        var ux = if (abs(sxy) > 1e-9) l1 - syy else if (sxx >= syy) 1.0 else 0.0
        var uy = if (abs(sxy) > 1e-9) sxy else if (sxx >= syy) 0.0 else 1.0
        val len = sqrt(ux * ux + uy * uy).takeIf { it > 0 } ?: return null
        ux /= len; uy /= len
        var minU = Double.MAX_VALUE; var maxU = -Double.MAX_VALUE
        var minV = Double.MAX_VALUE; var maxV = -Double.MAX_VALUE
        for (i in 0 until n) {
            val ax = xs[i] - mx; val ay = ys[i] - my
            val u = ax * ux + ay * uy
            val v = -ax * uy + ay * ux
            if (u < minU) minU = u; if (u > maxU) maxU = u
            if (v < minV) minV = v; if (v > maxV) maxV = v
        }
        val major = maxU - minU + 1
        val minor = maxV - minV + 1
        if (minor < 3 || major < 12) return null
        if (major > 0.35 * maxOf(w, h)) return null                // 칸 테두리처럼 긴 줄·큰 면은 제외
        val fill = n / (major * minor)
        if (fill < 0.85) return null                                // 반듯한 사각형
        val isBar = major / minor >= 2.0
        if (!isBar && n < w * h * 0.001) return null                 // 지움은 어느 정도 넓어야

        // 기울어진 사각형 바로 바깥 둘레(2~3px)를 한 바퀴 돌며 주변을 본다
        var ring = 0; var ringSame = 0; var ringInk = 0
        val inkLimit = if (white) 160 else 200
        for (off in intArrayOf(2, 3)) {
            val u0 = minU - off; val u1 = maxU + off
            val v0 = minV - off; val v1 = maxV + off
            val perim = ((u1 - u0) + (v1 - v0)) * 2
            val steps = perim.toInt().coerceAtLeast(8)
            for (k in 0 until steps) {
                val t = k.toDouble() / steps * perim
                val (u, v) = when {
                    t < u1 - u0 -> Pair(u0 + t, v0)
                    t < (u1 - u0) + (v1 - v0) -> Pair(u1, v0 + (t - (u1 - u0)))
                    t < 2 * (u1 - u0) + (v1 - v0) -> Pair(u1 - (t - (u1 - u0) - (v1 - v0)), v1)
                    else -> Pair(u0, v1 - (t - 2 * (u1 - u0) - (v1 - v0)))
                }
                val x = (mx + u * ux - v * uy).toInt()
                val y = (my + u * uy + v * ux).toInt()
                if (x < 0 || y < 0 || x >= w || y >= h) continue
                val p = y * w + x
                ring++
                if (mask[p]) ringSame++
                if (g[p] < inkLimit) ringInk++
            }
        }
        if (ring == 0) return null
        val sameFrac = ringSame.toDouble() / ring
        val inkFrac = ringInk.toDouble() / ring
        if (sameFrac > 0.35) return null                              // 둘레가 같은 색이면 띠가 아니라 바탕
        val strict: Boolean
        val ok: Boolean
        if (isBar) {
            val needStrict = if (white) 0.35 else 0.12
            val needLoose = if (white) 0.2 else 0.08
            strict = fill >= 0.9 && inkFrac >= needStrict
            ok = strict || (major / minor >= 2.5 && inkFrac >= needLoose)
        } else {
            // 하얗게 지운 면: 빈 칸·말풍선과 헷갈리지 않게 주변이 그림으로 꽉 차야
            strict = fill >= 0.9 && inkFrac >= (if (white) 0.6 else 0.25)
            ok = strict
        }
        if (!ok) return null
        var ang = Math.atan2(uy, ux)
        if (ang < 0) ang += Math.PI
        return Shape(if (isBar) 1 else 2, strict, mx, my, ang, minor, major)
    }
}
