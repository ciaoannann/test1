package com.jj.glasstalk

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager

/** 手機現在的聲音狀況，用白話寫出來：聲音走哪個出口、是不是通話模式、每條音量調到幾格。只問系統，不碰任何 App 的內容。 */
object AudioSnap {

    fun deviceName(d: AudioDeviceInfo?): String {
        if (d == null) return "沒有指定"
        val kind = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "手機自己的麥克風"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "手機聽筒"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "手機喇叭"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "藍牙（通話用的那條）"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "藍牙（聽音樂用的那條）"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "藍牙低功耗耳機"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "藍牙低功耗喇叭"
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "有線耳機"
            AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
            AudioDeviceInfo.TYPE_TELEPHONY -> "電話線路"
            else -> "其他（類型 ${d.type}）"
        }
        val name = d.productName?.toString().orEmpty()
        return if (name.isNotEmpty()) "$kind「$name」" else kind
    }

    fun modeName(mode: Int): String = when (mode) {
        AudioManager.MODE_NORMAL -> "一般（不是通話）"
        AudioManager.MODE_RINGTONE -> "響鈴中"
        AudioManager.MODE_IN_CALL -> "電話通話中"
        AudioManager.MODE_IN_COMMUNICATION -> "網路語音通話中"
        else -> "其他（$mode）"
    }

    fun text(context: Context): String {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val sb = StringBuilder()
        sb.append("模式：").append(modeName(am.mode)).append('\n')
        sb.append("通話的聲音現在走：").append(try { deviceName(am.communicationDevice) } catch (_: Throwable) { "讀不到" }).append('\n')
        try {
            sb.append("通話可以選的出口：").append(am.availableCommunicationDevices.joinToString("、") { deviceName(it) }).append('\n')
        } catch (_: Throwable) {
        }
        try {
            sb.append("接著的所有出聲裝置：").append(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString("、") { deviceName(it) }).append('\n')
        } catch (_: Throwable) {
        }
        sb.append(micLine(am)).append('\n')
        // 藍牙通話的「消回音、降噪」現在由誰做：on＝手機在做，off＝交給耳機（眼鏡）自己做
        try {
            val v = am.getParameters("bt_headset_nrec")
            sb.append("藍牙通話的消回音：").append(when {
                v.contains("=on") -> "手機在做（$v）"
                v.contains("=off") -> "手機沒做，交給眼鏡自己做（$v）"
                v.isBlank() -> "系統沒回答"
                else -> v
            }).append('\n')
        } catch (_: Throwable) {
        }
        fun vol(name: String, stream: Int) {
            try {
                sb.append("音量 ").append(name).append("：").append(am.getStreamVolume(stream)).append("／").append(am.getStreamMaxVolume(stream)).append('\n')
            } catch (_: Throwable) {
            }
        }
        vol("通話", AudioManager.STREAM_VOICE_CALL)
        vol("藍牙通話", 6)
        vol("媒體（音樂）", AudioManager.STREAM_MUSIC)
        sb.append("擴音開著：").append(am.isSpeakerphoneOn).append("，藍牙通話那條開著：").append(am.isBluetoothScoOn)
            .append("，有音樂在播：").append(am.isMusicActive).append("，手機麥克風被系統關掉：").append(am.isMicrophoneMute)
        return sb.toString()
    }

    /** 現在是哪一支麥克風在收音：問系統目前的收音清單，寫成一句白話。 */
    fun micLine(am: AudioManager): String {
        return try {
            val list = am.activeRecordingConfigurations
            if (list.isEmpty()) "現在收音的麥克風：沒有 App 在收音"
            else "現在收音的麥克風：" + list.joinToString("；") { c ->
                val d = c.audioDevice
                val who = when (d?.type) {
                    AudioDeviceInfo.TYPE_BUILTIN_MIC -> "手機自己的麥克風"
                    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "眼鏡的麥克風（走藍牙）"
                    else -> deviceName(d)
                }
                who + (if (c.isClientSilenced) "，被系統消音了" else "")
            }
        } catch (_: Throwable) {
            "現在收音的麥克風：讀不到"
        }
    }
}
