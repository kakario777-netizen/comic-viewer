package com.kakario.comicviewer.censor

import java.io.DataInputStream

/**
 * 아주 작은 학습 모델 계산기. 만화 쪽 위에 띠·모자이크를 얹은 그림으로 미리 학습해 둔 값으로 계산만 한다
 * — 인터넷·외부 서비스 안 씀. 값은 앱 안에 들어 있다.
 */
internal class CensorNet private constructor(private val res: String) {
    companion object {
        /** 1단계: 쪽 전체(긴 변 1280)를 훑어 8px 칸마다 [검은띠, 하얀띠, 모자이크] 의심 점수 */
        val finder = CensorNet("/censor_net.bin")
        /** 2단계: 의심 자리를 확대한 96px 조각이 [그냥 그림, 검은띠, 하얀띠, 모자이크] 중 무엇인지 */
        val checker = CensorNet("/censor_check.bin")
    }

    /** depth: 채널마다 따로 거르기 / 아니면 일반. relu·이전 값 더하기(skip)는 값 파일에 적힌 대로. */
    private class Layer(
        val depth: Boolean, val k: Int, val stride: Int, val dil: Int,
        val inC: Int, val outC: Int, val relu: Boolean, val saveIn: Boolean, val addSaved: Boolean,
        val w: FloatArray, val b: FloatArray,
    )

    private val layers: List<Layer> by lazy {
        DataInputStream(CensorNet::class.java.getResourceAsStream(res)!!.buffered()).use { d ->
            List(d.readInt()) {
                val h = IntArray(9) { d.readInt() }
                val nw = if (h[0] == 1) h[4] * h[1] * h[1] else h[5] * h[4] * h[1] * h[1]
                Layer(
                    h[0] == 1, h[1], h[2], h[3], h[4], h[5], h[6] == 1, h[7] == 1, h[8] == 1,
                    FloatArray(nw) { d.readFloat() }, FloatArray(h[5]) { d.readFloat() },
                )
            }
        }
    }

    /** p[종류][칸]: 로짓 */
    class Out(val w: Int, val h: Int, val p: Array<FloatArray>)

    fun run(gray: FloatArray, w0: Int, h0: Int): Out {
        var x = arrayOf(gray)
        var w = w0
        var h = h0
        var saved: Array<FloatArray>? = null
        for (l in layers) {
            if (l.saveIn) saved = x
            val ow = (w - 1) / l.stride + 1
            val oh = (h - 1) / l.stride + 1
            val y = if (l.k == 1) point(l, x, w * h) else conv(l, x, w, h, ow, oh)
            if (l.relu) for (c in y) for (i in c.indices) if (c[i] < 0f) c[i] = 0f
            if (l.addSaved) for (c in y.indices) { val a = y[c]; val s = saved!![c]; for (i in a.indices) a[i] += s[i] }
            x = y; w = ow; h = oh
        }
        return Out(w, h, x)
    }

    /** 1x1: 칸마다 채널을 섞는다. 입력 4개씩 묶어 빠르게. */
    private fun point(l: Layer, x: Array<FloatArray>, n: Int): Array<FloatArray> {
        val out = Array(l.outC) { c -> FloatArray(n).also { java.util.Arrays.fill(it, l.b[c]) } }
        val block = 2048 // 캐시에 들어가는 만큼씩
        var s = 0
        while (s < n) {
            val e = minOf(n, s + block)
            for (o in 0 until l.outC) {
                val y = out[o]
                val base = o * l.inC
                var c = 0
                while (c + 4 <= l.inC) {
                    val a0 = x[c]; val a1 = x[c + 1]; val a2 = x[c + 2]; val a3 = x[c + 3]
                    val w0 = l.w[base + c]; val w1 = l.w[base + c + 1]; val w2 = l.w[base + c + 2]; val w3 = l.w[base + c + 3]
                    for (i in s until e) y[i] += a0[i] * w0 + a1[i] * w1 + a2[i] * w2 + a3[i] * w3
                    c += 4
                }
                while (c < l.inC) {
                    val a = x[c]; val w0 = l.w[base + c]
                    for (i in s until e) y[i] += a[i] * w0
                    c++
                }
            }
            s = e
        }
        return out
    }

    /** 3x3 (바깥은 0으로 봄). */
    private fun conv(l: Layer, x: Array<FloatArray>, w: Int, h: Int, ow: Int, oh: Int): Array<FloatArray> {
        val r = l.dil
        val st = l.stride
        return Array(l.outC) { o ->
            val y = FloatArray(ow * oh)
            java.util.Arrays.fill(y, l.b[o])
            for (ic in (if (l.depth) o..o else 0 until l.inC)) {
                val a = x[ic]
                val base = (if (l.depth) o else o * l.inC + ic) * 9
                for (ky in 0..2) for (kx in 0..2) {
                    val wt = l.w[base + ky * 3 + kx]
                    val dx = (kx - 1) * r
                    // 0 <= i*st + dx < w 인 i만
                    val from = if (dx < 0) (-dx + st - 1) / st else 0
                    val to = minOf(ow, if (dx > 0) (w - 1 - dx) / st + 1 else ow)
                    for (j in 0 until oh) {
                        val sy = j * st + (ky - 1) * r
                        if (sy < 0 || sy >= h) continue
                        val si = sy * w + dx
                        val di = j * ow
                        if (st == 1) for (i in from until to) y[di + i] += a[si + i] * wt
                        else for (i in from until to) y[di + i] += a[si + i * st] * wt
                    }
                }
            }
            y
        }
    }
}
