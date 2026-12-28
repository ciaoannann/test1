package com.jj.glasstalk

import android.app.Activity
import android.app.AlertDialog

/**
 * 0.99.23：選小幫手平常聽口令用哪一個模型（JJ 12-28 10:48「你就在設定裡讓我選吧」）。
 * 設定頁跟聽力那一頁各有一顆，選了馬上算數，眼鏡那邊自動跟著換。
 */
object EarPick {
    private val NAMES = arrayOf("第一個（在眼鏡裡，原本的）", "第二個（在手機裡，中文比較準）", "兩個都聽，有一個聽到就做")

    fun label() = "小幫手聽口令用：" + arrayOf("第一個（原本的）", "第二個", "兩個都聽")[Prefs.earModel]

    fun ask(a: Activity, done: () -> Unit) {
        AlertDialog.Builder(a)
            .setTitle("小幫手聽口令用哪一個？")
            .setSingleChoiceItems(NAMES, Prefs.earModel) { d, i -> pick(a, i); d.dismiss(); done() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun pick(a: Activity, i: Int) {
        val say = when {
            i != 0 && !Ear2.ready(a) -> { Ear2.fetch(a); "選好了。第二個模型還在下載，下載好才會開始用" }
            i != 0 && !HelperLink.canPickModel() -> "選好了。眼鏡連上之後才會換過去"
            i == 0 -> "換回原本的"
            else -> "換好了。短句的聲音會從眼鏡傳到這支手機來認，不存、不上網"
        }
        Prefs.earModel = i
        DiagLog.add("第二個模型", "聽口令改用：" + NAMES[i])
        HelperLink.share(true)
        android.widget.Toast.makeText(a, say, android.widget.Toast.LENGTH_LONG).show()
    }
}
