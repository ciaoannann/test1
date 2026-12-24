package com.jj.glasstalk

/**
 * 鏡片圖：Claude 在文字回覆裡單獨寫一行「鏡片圖：名字」，GlassTalk 就去固定的地方把那張圖抓下來，
 * 交給眼鏡上的小幫手整張畫在鏡片上（小幫手從 0.13 起就會畫整張圖，手機這邊以前沒有路送）。
 *
 * 只認名字，不認網址：圖一律從 GlassTalk 自己程式庫的 lensimg 分支抓，
 * 畫面上出現別的網址也不會去抓。名字只能是小寫英數字跟減號。
 */
object LensImage {
    private val RE = Regex("^鏡片圖\\s*[：:]\\s*([a-z0-9][a-z0-9-]{0,30})\\s*$")

    fun name(text: String): String? = RE.find(text.trim())?.groupValues?.get(1)

    fun url(name: String) = "https://raw.githubusercontent.com/ciaoannann/test1/lensimg/$name.png"

    const val MAX_BYTES = 800_000

    /** 抓圖。失敗回傳 null 跟原因。不要在主執行緒叫。 */
    fun fetch(name: String): Pair<ByteArray?, String> {
        var c: java.net.HttpURLConnection? = null
        return try {
            c = java.net.URL(url(name)).openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 8000
            c.readTimeout = 8000
            c.instanceFollowRedirects = false
            val code = c.responseCode
            if (code != 200) return Pair(null, "伺服器回 $code")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16384)
            c.inputStream.use { ins ->
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) return Pair(null, "圖太大（超過 ${MAX_BYTES / 1000} KB）")
                }
            }
            val b = out.toByteArray()
            // 只收 PNG
            if (b.size < 8 || b[0] != 0x89.toByte() || b[1] != 'P'.code.toByte() || b[2] != 'N'.code.toByte() || b[3] != 'G'.code.toByte()) {
                return Pair(null, "不是 PNG 圖")
            }
            Pair(b, "")
        } catch (e: Throwable) {
            Pair(null, e.javaClass.simpleName + (e.message?.let { "：" + it.take(60) } ?: ""))
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }
}
