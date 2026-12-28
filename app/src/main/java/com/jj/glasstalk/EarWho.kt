package com.jj.glasstalk

import android.content.Context

/**
 * 0.99.45（JJ 12-28 16:57「訓練的時候，新增使用者，然後點進去輸入姓名，之後我才能整理這些注音檔，不然現在全部混在一起」）：
 * 練習是誰在念。唸法、錄音、成績都分開放；認口令的時候還是全部人的都認。
 * 第一個是他自己（名字先寫「我」，可以改），以前錄的、教過的都算他的，檔案不搬。名字只存在這支手機，不寫進紀錄。
 */
object EarWho {
    const val ME = "u0"
    class User(val id: String, val name: String)

    fun users(): List<User> {
        val l = Prefs.earUsers.lines().mapNotNull { x -> val i = x.indexOf('|'); if (i > 0 && i < x.length - 1) User(x.substring(0, i), x.substring(i + 1)) else null }
        return if (l.any { it.id == ME }) l else listOf(User(ME, "我")) + l
    }
    private fun save(l: List<User>) { Prefs.earUsers = l.joinToString("\n") { it.id + "|" + it.name } }

    /** 現在練的是誰。 */
    var now: String
        get() = Prefs.earWho.takeIf { w -> users().any { it.id == w } } ?: ME
        set(v) { Prefs.earWho = v }
    fun name(id: String = now) = users().firstOrNull { it.id == id }?.name ?: "我"
    val many get() = users().size > 1

    /** 名字要能當資料夾的名字。 */
    fun clean(t: String) = t.replace(Regex("[\\\\/:*?\"<>|｜\\r\\n\\t]"), "").trim().trim('.').take(12)
    /** 不能用就回傳為什麼。 */
    fun bad(t: String, id: String? = null): String? {
        val n = clean(t)
        return if (n.isEmpty()) "名字還沒寫" else if (users().any { it.id != id && it.name.equals(n, true) }) "已經有「$n」了" else null
    }
    fun add(t: String): User {
        val l = users()
        val u = User("u" + ((l.maxOfOrNull { it.id.drop(1).toIntOrNull() ?: 0 } ?: 0) + 1), clean(t))
        save(l + u); now = u.id
        DiagLog.add("練習", "新增一個使用者（${u.id}），現在一共 ${l.size + 1} 個")
        return u
    }
    fun rename(c: Context, id: String, t: String): Boolean {
        val n = clean(t)
        if (!EarClips.renameDir(c, id, n)) return false
        save(users().map { if (it.id == id) User(id, n) else it })
        return true
    }
    /** 沒有唸法也沒有錄音的才刪得掉，不會一次刪掉一堆東西。 */
    fun empty(c: Context, id: String) = id != ME && EarLearn.list(id).isEmpty() && EarClips.files(c, id).isEmpty()
    fun remove(id: String) { if (id == ME) return; save(users().filter { it.id != id }); if (Prefs.earWho == id) now = ME }

    // 哪一種唸法是誰的，一行一種「哪一句|音|誰」。沒寫的就是他自己的
    private fun map(): LinkedHashMap<String, String> {
        val m = LinkedHashMap<String, String>()
        for (l in Prefs.earOwner.lines()) { val i = l.lastIndexOf('|'); if (i > 0) m[l.substring(0, i)] = l.substring(i + 1) }
        return m
    }
    fun of(code: String, f: String) = map()["$code|$f"] ?: ME
    fun set(code: String, f: String, id: String) {
        val m = map(); m.remove("$code|$f"); if (id != ME) m["$code|$f"] = id
        Prefs.earOwner = m.entries.joinToString("\n") { it.key + "|" + it.value }
    }
    fun owners(): Map<String, String> = map()
}
