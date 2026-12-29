package com.jj.glasstalk

/**
 * 0.99.59（JJ 12-29 10:43 傳了 ChatGPT 的截圖：「右下角藍色的鍵 是語音鍵」）：
 * ChatGPT 那顆語音鍵在無障礙的清單裡看不到（12-29 10:42 量到，最下面那一整排都沒有），所以改用看的：
 * 請手機拍一張目前的畫面，在下半部靠右找「一顆藍色的圓」，回報它的正中間。
 * 照片只在記憶體裡找顏色，找完就丟，不存、不寫進紀錄、不送出去。
 */
object BlueKey {
    /** 正中間的位置（像素）跟寬度佔畫面的百分比。 */
    class Hit(val x: Int, val y: Int, val wide: Int)

    /** 開一條自己的線去拍，不可以在主線上叫。找不到就是 null。 */
    fun look(): Hit? {
        val raw = ProcessBuilder("su", "-c", "screencap").start().let { p -> val b = p.inputStream.readBytes(); p.waitFor(); b }
        if (raw.size < 64) return null
        fun int(i: Int) = (raw[i].toInt() and 255) or ((raw[i + 1].toInt() and 255) shl 8) or ((raw[i + 2].toInt() and 255) shl 16) or ((raw[i + 3].toInt() and 255) shl 24)
        val w = int(0); val h = int(4)
        if (w !in 300..4000 || h !in 300..6000) return null
        val head = raw.size - w * h * 4
        if (head !in 12..64) return null
        return find(w, h) { x, y -> val i = head + (y * w + x) * 4; ((raw[i].toInt() and 255) shl 16) or ((raw[i + 1].toInt() and 255) shl 8) or (raw[i + 2].toInt() and 255) }
    }

    fun find(w: Int, h: Int, rgb: (Int, Int) -> Int): Hit? {
        val s = (w / 360).coerceAtLeast(1); val gw = w / s; val gh = h / s; val top = gh * 40 / 100
        val m = BooleanArray(gw * gh)
        for (y in top until gh) for (x in gw / 2 until gw) {
            val c = rgb(x * s, y * s); val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            m[y * gw + x] = b >= 200 && b - r >= 90 && b - g >= 50
        }
        var best: Hit? = null
        val q = IntArray(gw * gh)
        for (start in m.indices) {
            if (!m[start]) continue
            var a = 0; var z = 0; q[z++] = start; m[start] = false
            var x0 = gw; var x1 = 0; var y0 = gh; var y1 = 0
            while (a < z) {
                val p = q[a++]; val x = p % gw; val y = p / gw
                if (x < x0) x0 = x; if (x > x1) x1 = x; if (y < y0) y0 = y; if (y > y1) y1 = y
                if (x > 0 && m[p - 1]) { m[p - 1] = false; q[z++] = p - 1 }
                if (x < gw - 1 && m[p + 1]) { m[p + 1] = false; q[z++] = p + 1 }
                if (y > 0 && m[p - gw]) { m[p - gw] = false; q[z++] = p - gw }
                if (y < gh - 1 && m[p + gw]) { m[p + gw] = false; q[z++] = p + gw }
            }
            val bw = x1 - x0 + 1; val bh = y1 - y0 + 1
            // 截圖上量到：寬是畫面的 7.8%、正圓、裡面七成是藍的（中間是白色的聲波）、在橫 85%
            if (bw * 1000 !in gw * 55..gw * 105 || bw * 100 !in bh * 80..bh * 125 || z * 100 < bw * bh * 50) continue
            val cx = (x0 + x1) / 2
            if (cx * 100 < gw * 65) continue
            val hit = Hit(cx * s, (y0 + y1) / 2 * s, bw * 100 / gw)
            if (best == null || hit.y > best!!.y) best = hit
        }
        return best
    }
}
