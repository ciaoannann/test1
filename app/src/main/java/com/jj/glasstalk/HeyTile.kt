package com.jj.glasstalk

import android.app.Activity
import android.app.PendingIntent
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast

/**
 * 0.86.8：下拉控制中心裡的「叫 Claude」（JJ 12-27 12:42 看圖、12:46 選 3 號圖案）。
 * 按下去跟通知那顆、跟說「Hey Claude」做一樣的事，都走 HeyActivity → MirrorService.buttonHey()。
 * 語音開著就亮，沒開是灰的；亮起來是什麼顏色由手機決定。
 */
class HeyTile : TileService() {

    override fun onTileAdded() {
        Prefs.tileAdded = true
        DiagLog.add("口袋", "控制中心：「叫 Claude」放進去了")
        MirrorService.onNote?.invoke()
    }

    override fun onTileRemoved() {
        Prefs.tileAdded = false
        DiagLog.add("口袋", "控制中心：「叫 Claude」被拿掉了")
        MirrorService.onNote?.invoke()
    }

    override fun onStartListening() {
        if (!Prefs.tileAdded) { Prefs.tileAdded = true; MirrorService.onNote?.invoke() }
        val t = qsTile ?: return
        t.label = LABEL
        t.icon = Icon.createWithResource(this, R.drawable.ic_tile_glasses)
        t.state = if (MirrorService.onButton != null && AwayEar.voice) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.updateTile()
    }

    override fun onClick() {
        DiagLog.add("口袋", "按了控制中心的「叫 Claude」")
        // 手機鎖著：系統先要指紋，解開了才做
        if (isLocked) unlockAndRun { go() } else go()
    }

    private fun go() {
        val i = Intent(this, HeyActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 12, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            } else {
                @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                startActivityAndCollapse(i)
            }
        } catch (t: Throwable) { DiagLog.error("口袋", "控制中心的按鈕開不起來", t) }
    }

    companion object { const val LABEL = "叫 Claude" }
}

/**
 * 問 JJ 要不要把「叫 Claude」放進控制中心（系統自己的小視窗，Android 13 才有）。
 * 系統規定問的時候我們的畫面要在最前面，所以開一個透明的畫面，問完就關。只有他自己按了通知上的「放進控制中心」才會來這裡。
 */
class AddTileActivity : Activity() {
    private var asked = false
    private val main = Handler(Looper.getMainLooper())

    override fun onResume() {
        super.onResume()
        if (asked) return
        asked = true
        main.postDelayed({ ask() }, 350L)
        main.postDelayed({ if (!isFinishing) finish() }, 60_000L)
    }

    private fun ask() {
        if (Build.VERSION.SDK_INT < 33) { byHand("這支手機的 Android 沒有這個小視窗"); return }
        try {
            getSystemService(StatusBarManager::class.java).requestAddTileService(
                ComponentName(this, HeyTile::class.java), HeyTile.LABEL,
                Icon.createWithResource(this, R.drawable.ic_tile_glasses), mainExecutor
            ) { r ->
                DiagLog.add("口袋", "控制中心：問他要不要加，結果=" + when (r) { 0 -> "沒有加"; 1 -> "本來就在"; 2 -> "加好了"; else -> "系統不給問（$r）" })
                when (r) {
                    1, 2 -> { Prefs.tileAdded = true; MirrorService.onNote?.invoke(); finish() }
                    0 -> finish()
                    else -> byHand("系統不給問（$r）")
                }
            }
        } catch (t: Throwable) { DiagLog.error("口袋", "控制中心：問不出來", t); byHand(t.javaClass.simpleName) }
    }

    private fun byHand(why: String) {
        DiagLog.add("口袋", "控制中心：要他自己加（$why）")
        Toast.makeText(this, "請下拉控制中心，按「編輯」，把「叫 Claude」拖進去", Toast.LENGTH_LONG).show()
        finish()
    }
}
