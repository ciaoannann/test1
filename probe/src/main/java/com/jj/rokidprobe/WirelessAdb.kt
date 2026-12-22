package com.jj.rokidprobe

import android.content.Context
import android.os.Build
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec

/**
 * 跟眼鏡做「無線偵錯」用的連線：先用配對碼配對一次，之後就能直接連。
 * 手機這邊的身分是一把自己產生的金鑰，只存在這個 App 的私有資料夾裡，不會離開手機。
 */
class WirelessAdb private constructor(ctx: Context) : AbsAdbConnectionManager() {

    private val key: PrivateKey
    private val cert: Certificate

    init {
        setApi(Build.VERSION.SDK_INT)
        val kf = File(ctx.filesDir, "wadb.key")
        val cf = File(ctx.filesDir, "wadb.crt")
        if (kf.exists() && cf.exists()) {
            key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
            cert = CertificateFactory.getInstance("X.509").generateCertificate(cf.inputStream())
        } else {
            val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
            val der = selfSigned(kp.private, kp.public.encoded)
            kf.writeBytes(kp.private.encoded)
            cf.writeBytes(der)
            key = kp.private
            cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream())
        }
    }

    override fun getPrivateKey(): PrivateKey = key
    override fun getCertificate(): Certificate = cert
    override fun getDeviceName(): String = "RokidProbe"

    companion object {
        @Volatile private var inst: WirelessAdb? = null
        fun get(ctx: Context): WirelessAdb = inst ?: synchronized(this) {
            inst ?: WirelessAdb(ctx.applicationContext).also { inst = it }
        }

        // ── 自己組一張最簡單的自簽憑證（X.509 v3，SHA256withRSA）──
        private fun len(n: Int): ByteArray = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            else -> byteArrayOf(0x82.toByte(), (n shr 8).toByte(), n.toByte())
        }

        private fun tlv(tag: Int, vararg parts: ByteArray): ByteArray {
            val body = ByteArrayOutputStream().apply { parts.forEach { write(it) } }.toByteArray()
            return ByteArrayOutputStream().apply { write(tag); write(len(body.size)); write(body) }.toByteArray()
        }

        private fun selfSigned(priv: PrivateKey, spki: ByteArray): ByteArray {
            // 1.2.840.113549.1.1.11 = sha256WithRSAEncryption
            val sigAlg = tlv(0x30, byteArrayOf(0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B), byteArrayOf(0x05, 0x00))
            // CN=RokidProbe（2.5.4.3 = commonName）
            val name = tlv(0x30, tlv(0x31, tlv(0x30, byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03), tlv(0x0C, "RokidProbe".toByteArray()))))
            val validity = tlv(0x30, tlv(0x17, "250101000000Z".toByteArray()), tlv(0x17, "491231235959Z".toByteArray()))
            val version = tlv(0xA0, tlv(0x02, byteArrayOf(0x02)))
            val serial = tlv(0x02, BigInteger.valueOf(System.currentTimeMillis()).toByteArray())
            val tbs = tlv(0x30, version, serial, sigAlg, name, validity, name, spki)
            val sig = Signature.getInstance("SHA256withRSA").apply { initSign(priv); update(tbs) }.sign()
            return tlv(0x30, tbs, sigAlg, tlv(0x03, byteArrayOf(0x00), sig))
        }
    }
}
