package com.jj.glasstalk

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * 0.88.1：控制中心的「Claude 收音／Claude 靜音」（JJ 12-27 13:43「控制欄呢？」13:46 字要帶 Claude）。
 * 跟通知上那顆「靜音／收音」做一樣的事，都走 MirrorService.buttonMic()。語音沒開的時候是灰的、按不動。
 */
class MicTile : TileService() {

    override fun onTileAdded() { DiagLog.add("麥克風", "控制中心：麥克風那顆放進去了") }

    override fun onStartListening() {
        val t = qsTile ?: return
        val s = MirrorService.micNow
        t.label = when (s) { MicTruth.Show.ON -> "Claude 收音"; MicTruth.Show.OFF -> "Claude 靜音"; MicTruth.Show.NONE -> "Claude 沒開" }
        t.icon = Icon.createWithResource(this, if (s == MicTruth.Show.OFF) R.drawable.ic_tile_mic_off else R.drawable.ic_tile_mic)
        t.state = when (s) { MicTruth.Show.ON -> Tile.STATE_ACTIVE; MicTruth.Show.OFF -> Tile.STATE_INACTIVE; MicTruth.Show.NONE -> Tile.STATE_UNAVAILABLE }
        t.updateTile()
    }

    override fun onClick() {
        DiagLog.add("麥克風", "按了控制中心的麥克風")
        MirrorService.onMic?.invoke()
    }

    companion object {
        /** 狀態變了，請系統重畫這一顆（控制中心沒打開的時候不會做事）。 */
        fun refresh(c: Context) = try { requestListeningState(c, ComponentName(c, MicTile::class.java)) } catch (_: Throwable) {}
    }
}
