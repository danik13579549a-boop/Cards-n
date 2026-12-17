package com.example.durakoutline

/**
 * Быстрый поиск карт без ИИ: ищет светлые связные области,
 * похожие по пропорциям и заполненности на игральную карту.
 */
class CardDetector {
    private var mask = ByteArray(0)
    private var seen = ByteArray(0)
    private var stack = IntArray(0)

    fun detect(px: IntArray, w: Int, h: Int, thr: Int, minPct: Int): List<CardBox> {
        val n = w * h
        if (mask.size != n) {
            mask = ByteArray(n)
            seen = ByteArray(n)
            stack = IntArray(n)
        }
        seen.fill(0)
        for (i in 0 until n) {
            val c = px[i]
            val bright = ((c shr 16) and 255) >= thr &&
                ((c shr 8) and 255) >= thr &&
                (c and 255) >= thr
            mask[i] = if (bright) 1 else 0
        }

        val minH = h * minPct / 100f
        val maxH = h * 0.6f
        val out = ArrayList<CardBox>()

        for (s in 0 until n) {
            if (mask[s].toInt() == 0 || seen[s].toInt() != 0) continue
            var sp = 0
            stack[sp++] = s
            seen[s] = 1
            var x0 = w
            var y0 = h
            var x1 = 0
            var y1 = 0
            var cnt = 0
            while (sp > 0) {
                val idx = stack[--sp]
                val x = idx % w
                val y = idx / w
                cnt++
                if (x < x0) x0 = x
                if (x > x1) x1 = x
                if (y < y0) y0 = y
                if (y > y1) y1 = y
                if (x > 0) {
                    val m = idx - 1
                    if (mask[m].toInt() != 0 && seen[m].toInt() == 0) { seen[m] = 1; stack[sp++] = m }
                }
                if (x < w - 1) {
                    val m = idx + 1
                    if (mask[m].toInt() != 0 && seen[m].toInt() == 0) { seen[m] = 1; stack[sp++] = m }
                }
                if (y > 0) {
                    val m = idx - w
                    if (mask[m].toInt() != 0 && seen[m].toInt() == 0) { seen[m] = 1; stack[sp++] = m }
                }
                if (y < h - 1) {
                    val m = idx + w
                    if (mask[m].toInt() != 0 && seen[m].toInt() == 0) { seen[m] = 1; stack[sp++] = m }
                }
            }
            val bw = x1 - x0 + 1
            val bh = y1 - y0 + 1
            if (bh < minH || bh > maxH) continue
            val ar = bw.toFloat() / bh
            if (ar < 0.45f || ar > 0.95f) continue
            if (cnt.toFloat() / (bw * bh) < 0.6f) continue
            out.add(CardBox(x0.toFloat() / w, y0.toFloat() / h, bw.toFloat() / w, bh.toFloat() / h))
        }
        return out
    }
}
