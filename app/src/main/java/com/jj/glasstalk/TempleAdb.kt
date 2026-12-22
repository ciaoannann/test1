package com.jj.glasstalk

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.File
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec

/**
 * 跟眼鏡的「無線偵錯」連線。身分用的是「Rokid 探測」配對時那一把金鑰（由 Temple 借過來放在這個 App 的私有資料夾），
 * 所以不用再配對一次。金鑰不會離開手機。
 */
class TempleAdb private constructor(ctx: Context) : AbsAdbConnectionManager() {
    private val key: PrivateKey
    private val cert: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(File(ctx.filesDir, "wadb.key").readBytes()))
        cert = CertificateFactory.getInstance("X.509").generateCertificate(File(ctx.filesDir, "wadb.crt").inputStream())
    }

    override fun getPrivateKey(): PrivateKey = key
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "RokidProbe"

    companion object {
        @Volatile private var inst: TempleAdb? = null
        fun get(ctx: Context): TempleAdb = inst ?: synchronized(this) {
            inst ?: TempleAdb(ctx.applicationContext).also { inst = it }
        }
    }
}
