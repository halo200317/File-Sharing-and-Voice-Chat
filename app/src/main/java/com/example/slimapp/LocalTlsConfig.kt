package com.example.slimapp

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocketFactory

object LocalTlsConfig {

    private const val KEYSTORE_FILE = "plainchat_lan.p12"
    private const val KEY_ALIAS = "plainchat"
    private val PASSWORD = "PlainChatLanPass2026".toCharArray()

    fun createServerSocketFactory(context: Context): SSLServerSocketFactory? {
        return runCatching {
            val ksFile = File(context.applicationContext.filesDir, KEYSTORE_FILE)
            if (!ksFile.exists() || ksFile.length() <= 0L) {
                generateKeyStore(ksFile)
            }
            val keyStore = KeyStore.getInstance("PKCS12")
            FileInputStream(ksFile).use { keyStore.load(it, PASSWORD) }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(keyStore, PASSWORD)
            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(kmf.keyManagers, null, SecureRandom())
            sslContext.serverSocketFactory
        }.getOrNull()
    }

    /**
     * 首次启动时在本机生成自签名证书（每台手机的私钥都不同）。
     * 浏览器只有在 https 页面上才允许网页使用麦克风。
     */
    private fun generateKeyStore(file: File) {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val certDer = buildSelfSignedCert(pair)
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(certDer))
        val keyStore = KeyStore.getInstance("PKCS12")
        keyStore.load(null, null)
        keyStore.setKeyEntry(KEY_ALIAS, pair.private, PASSWORD, arrayOf(cert))
        val tmp = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(tmp).use { keyStore.store(it, PASSWORD) }
        tmp.renameTo(file)
    }

    private fun buildSelfSignedCert(pair: KeyPair): ByteArray {
        // SHA256withRSA: 1.2.840.113549.1.1.11
        val sigAlg = seq(
            tlv(0x06, bytes(0x2A, 0x86, 0x48, 0x86, 0xF7, 0x0D, 0x01, 0x01, 0x0B)),
            tlv(0x05, ByteArray(0))
        )
        // CN=PlainChat LAN
        val name = seq(
            tlv(0x31, seq(tlv(0x06, bytes(0x55, 0x04, 0x03)), tlv(0x0C, "PlainChat LAN".toByteArray())))
        )
        val now = System.currentTimeMillis()
        val day = 24L * 60L * 60L * 1000L
        // 起始时间提前一年，容忍其他设备时钟不准
        val validity = seq(time(Date(now - 365L * day)), time(Date(now + 3650L * day)))
        val serial = tlv(0x02, BigInteger(63, SecureRandom()).add(BigInteger.ONE).toByteArray())
        val version = tlv(0xA0, tlv(0x02, bytes(0x02))) // X.509 v3
        // subjectAltName (2.5.29.17): DNS:plainchat.local
        val altNames = seq(tlv(0x82, "plainchat.local".toByteArray()))
        val extensions = tlv(0xA3, seq(seq(tlv(0x06, bytes(0x55, 0x1D, 0x11)), tlv(0x04, altNames))))
        val tbs = seq(version, serial, sigAlg, name, validity, name, pair.public.encoded, extensions)
        val signature = Signature.getInstance("SHA256withRSA").run {
            initSign(pair.private)
            update(tbs)
            sign()
        }
        return seq(tbs, sigAlg, tlv(0x03, bytes(0x00) + signature))
    }

    private fun time(date: Date): ByteArray {
        val format = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        val full = format.format(date)
        // RFC 5280：2050 年以前用 UTCTime
        return if (full.substring(0, 4).toInt() < 2050) {
            tlv(0x17, full.substring(2).toByteArray())
        } else {
            tlv(0x18, full.toByteArray())
        }
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun seq(vararg parts: ByteArray): ByteArray {
        val body = ByteArrayOutputStream()
        parts.forEach { body.write(it) }
        return tlv(0x30, body.toByteArray())
    }

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val n = body.size
        when {
            n < 128 -> out.write(n)
            n < 256 -> {
                out.write(0x81)
                out.write(n)
            }
            else -> {
                out.write(0x82)
                out.write(n shr 8)
                out.write(n and 0xFF)
            }
        }
        out.write(body)
        return out.toByteArray()
    }
}
