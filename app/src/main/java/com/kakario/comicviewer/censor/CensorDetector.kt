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
        val (b, eb) = bars(g, w, h, white = false)
        val (wb, ew) = bars(g, w, h, white = true)
        return PageResult(mosaic(g, w, h), b, wb, eb + ew)
    }

    // ───────────────────────── 모자이크

    private val TIERS = arrayOf(
        Triple(40, 12, 5..10),
        Triple(64, 24, 11..20),
        Triple(128, 48, 21..40),
    )

    /** 모자이크로 보이는 창(구역) 수. */
    private fun mosaic(g: IntArray, w: Int, h: Int): Int {
        val dx = IntArray(w * h)
        val dy = IntArray(w * h)
        for (y in 0 until h) {
            val r = y * w
            for (x in 1 until w) dx[r + x] = abs(g[r + x] - g[r + x - 1])
            if (y > 0) for (x in 0 until w) dy[r + x] = abs(g[r + x] - g[r - w + x])
        }
        var found = 0
        for ((ws, step, sizes) in TIERS) {
            val col = FloatArray(ws)
            val row = FloatArray(ws)
            var y0 = 0
            while (y0 + ws <= h) {
                var x0 = 0
                while (x0 + ws <= w) {
                    java.util.Arrays.fill(col, 0f)
                    java.util.Arrays.fill(row, 0f)
                    var any = 0
                    for (yy in 0 until ws) {
                        val r = (y0 + yy) * w + x0
                        var rs = 0
                        for (xx in 0 until ws) {
                            col[xx] += dx[r + xx].toFloat()
                            rs += dy[r + xx]
                        }
                        row[yy] = rs.toFloat()
                        any += rs
                    }
                    if (any > 0) {
                        for (i in 0 until ws) { col[i] /= ws; row[i] /= ws }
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

    /** 간격 b마다 강한 경계가 있고 나머지는 거의 평평한지. */
    private fun gridLike(prof: FloatArray, ws: Int, b: Int): Boolean {
        for (o in 0 until b) {
            var lineSum = 0f; var lineN = 0; var strong = 0
            var otherSum = 0f; var otherN = 0
            for (i in 1 until ws) {
                val v = prof[i]
                if (i % b == o) {
                    lineSum += v; lineN++
                    if (v > 6f) strong++
                } else {
                    otherSum += v; otherN++
                }
            }
            if (lineN < 3 || otherN == 0) continue
            val lm = lineSum / lineN
            val om = otherSum / otherN
            if (om < 2.5f && lm > 10f && strong >= lineN * 0.8f) return true
        }
        return false
    }

    // ───────────────────────── 검은 띠

    /** 검은(또는 하얀) 띠로 보이는 덩어리 수. 계산을 줄이려고 긴 변 800px 정도로 줄여서 본다. */
    /** 반환: (띠 수, 지움 면 수) */
    private fun bars(g0: IntArray, w0: Int, h0: Int, white: Boolean): Pair<Int, Int> {
        val s = maxOf(1, (maxOf(w0, h0) + 799) / 800)
        val w = w0 / s
        val h = h0 / s
        if (w < 50 || h < 50) return 0 to 0
        val g = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) g[y * w + x] = g0[(y * s) * w0 + x * s]
        val black = BooleanArray(w * h) { if (white) g[it] > 238 else g[it] < 40 } // 띠 색 칸
        val seen = BooleanArray(w * h)
        val total = w * h
        val minArea = (total * 0.0003).toInt().coerceAtLeast(40)
        val maxArea = (total * 0.06).toInt()
        val stack = IntArray(total)
        val compX = IntArray(maxArea + 1)
        val compY = IntArray(maxArea + 1)
        var bars = 0
        var erases = 0
        for (start in 0 until total) {
            if (!black[start] || seen[start]) continue
            // 덩어리 하나 모으기
            var sp = 0
            stack[sp++] = start
            seen[start] = true
            var n = 0
            var tooBig = false
            var touchesEdge = false
            var minX = w; var maxX = 0; var minY = h; var maxY = 0
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % w
                val y = p / w
                if (n <= maxArea) { compX[n] = x; compY[n] = y } else tooBig = true
                n++
                if (x == 0 || y == 0 || x == w - 1 || y == h - 1) touchesEdge = true
                if (x < minX) minX = x; if (x > maxX) maxX = x
                if (y < minY) minY = y; if (y > maxY) maxY = y
                if (x > 0) { val q = p - 1; if (black[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                if (x < w - 1) { val q = p + 1; if (black[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                if (y > 0) { val q = p - w; if (black[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
                if (y < h - 1) { val q = p + w; if (black[q] && !seen[q]) { seen[q] = true; stack[sp++] = q } }
            }
            if (tooBig || touchesEdge || n < minArea) continue
            when (shapeKind(compX, compY, n, w, h, g, black, minX, maxX, minY, maxY, white)) {
                1 -> bars++
                2 -> erases++
            }
        }
        return bars to erases
    }

    /** 0 = 아님, 1 = 띠(가늘고 긴 막대), 2 = 지움(넓은 면을 반듯하게 칠함) */
    private fun shapeKind(
        xs: IntArray, ys: IntArray, n: Int, w: Int, h: Int, g: IntArray, black: BooleanArray,
        minX: Int, maxX: Int, minY: Int, maxY: Int, white: Boolean,
    ): Int {
        // 방향(기울기) 구하기: 좌표의 분산으로 긴 축 찾기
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
        val len = sqrt(ux * ux + uy * uy).takeIf { it > 0 } ?: return 0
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
        if (minor < 4 || major < 12) return 0
        if (major > 0.35 * maxOf(w, h)) return 0                    // 칸 테두리처럼 긴 줄·큰 면은 제외
        if (n / (major * minor) < 0.9) return 0                     // 반듯하게 꽉 찬 사각형
        val isBarShape = major / minor >= 2.0                       // 가늘고 길면 띠, 아니면 '지움' 후보
        if (!isBarShape && n < w * h * 0.001) return 0              // 지움은 어느 정도 넓어야
        // 주변 띠(3px): 검은 데가 적고, 하얀 바탕만 있지 않고 그림이 있어야 함
        val m = 3
        val x0 = maxOf(0, minX - m); val x1 = minOf(w - 1, maxX + m)
        val y0 = maxOf(0, minY - m); val y1 = minOf(h - 1, maxY + m)
        var ring = 0; var ringBlack = 0; var ringInk = 0
        for (y in y0..y1) for (x in x0..x1) {
            val inner = x in minX..maxX && y in minY..maxY
            if (inner) continue
            val p = y * w + x
            ring++
            if (black[p]) ringBlack++
            if (g[p] < (if (white) 150 else 200)) ringInk++
        }
        if (ring == 0) return 0
        if (ringBlack > ring * 0.35) return 0
        // 검은 띠: 주변에 그림이 조금은 있어야 / 하얀 띠: 주변이 그림(어두운 선·톤)으로 꽤 차 있어야 (말풍선·여백 제외)
        val needInk = when {
            !isBarShape && white -> 0.6   // 하얗게 지운 면: 빈 칸·말풍선과 헷갈리지 않게 주변이 그림으로 꽉 차야
            !isBarShape -> 0.25
            white -> 0.35
            else -> 0.12
        }
        if (ringInk < ring * needInk) return 0
        return if (isBarShape) 1 else 2
    }
}
