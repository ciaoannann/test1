package com.jj.glasstalk

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 直接呼叫 Claude API（Messages API，串流模式）。
 * 需要使用者自己的 API 金鑰，在 App 的「設定」裡輸入。
 */
class ClaudeClient(private val apiKey: String, private val model: String) {

    @Volatile
    private var conn: HttpURLConnection? = null

    @Volatile
    private var cancelled = false

    /** 中斷進行中的請求。 */
    fun cancel() {
        cancelled = true
        val c = conn
        if (c != null) {
            try {
                c.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * 送出對話並逐段回傳文字。這個函式會阻塞，請在背景執行緒呼叫。
     * @param messages 依序的對話，first = "user" 或 "assistant"，second = 內容
     * @return 完整的回答文字
     */
    @Throws(IOException::class)
    fun stream(
        system: String,
        messages: List<Pair<String, String>>,
        onDelta: (String) -> Unit
    ): String {
        cancelled = false
        val body = JSONObject()
        body.put("model", model)
        body.put("max_tokens", 1024)
        body.put("stream", true)
        body.put("system", system)
        val arr = JSONArray()
        for (m in messages) {
            arr.put(JSONObject().put("role", m.first).put("content", m.second))
        }
        body.put("messages", arr)

        val c = URL("https://api.anthropic.com/v1/messages").openConnection() as HttpURLConnection
        conn = c
        val full = StringBuilder()
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 15000
            c.readTimeout = 60000
            c.doOutput = true
            c.setRequestProperty("content-type", "application/json")
            c.setRequestProperty("accept", "text/event-stream")
            c.setRequestProperty("x-api-key", apiKey)
            c.setRequestProperty("anthropic-version", "2023-06-01")
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

            val code = c.responseCode
            if (code !in 200..299) {
                val errText = try {
                    c.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                } catch (_: Exception) {
                    ""
                }
                throw IOException(describeHttpError(code, errText))
            }

            BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (cancelled) break
                    if (!line.startsWith("data:")) continue
                    val payload = line.substring(5).trim()
                    if (payload.isEmpty()) continue
                    val ev = try {
                        JSONObject(payload)
                    } catch (_: Exception) {
                        continue
                    }
                    when (ev.optString("type")) {
                        "content_block_delta" -> {
                            val delta = ev.optJSONObject("delta")
                            if (delta != null && delta.optString("type") == "text_delta") {
                                val t = delta.optString("text")
                                if (t.isNotEmpty()) {
                                    full.append(t)
                                    onDelta(t)
                                }
                            }
                        }
                        "error" -> {
                            val msg = ev.optJSONObject("error")?.optString("message") ?: "未知錯誤"
                            throw IOException("Claude 回報錯誤：$msg")
                        }
                        "message_stop" -> return full.toString()
                    }
                }
            }
        } catch (e: IOException) {
            if (cancelled) return full.toString()
            throw e
        } finally {
            conn = null
            try {
                c.disconnect()
            } catch (_: Exception) {
            }
        }
        return full.toString()
    }

    private fun describeHttpError(code: Int, raw: String): String {
        val apiMsg = try {
            JSONObject(raw).optJSONObject("error")?.optString("message") ?: ""
        } catch (_: Exception) {
            ""
        }
        val hint = when (code) {
            401 -> "API 金鑰不正確，請到「設定」檢查"
            403 -> "這把 API 金鑰沒有權限"
            404 -> "找不到模型「$model」，請到「設定」換一個"
            429 -> "用量或速率已達上限，請稍後再試"
            400 -> "請求格式有問題"
            in 500..599 -> "Claude 伺服器暫時忙碌，請稍後再試"
            else -> "連線失敗"
        }
        return if (apiMsg.isNotEmpty()) "$hint（$code：$apiMsg）" else "$hint（$code）"
    }
}
