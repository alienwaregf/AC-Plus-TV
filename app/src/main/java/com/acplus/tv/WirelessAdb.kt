package com.acplus.tv

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.sun.misc.BASE64Encoder
import android.sun.security.x509.AlgorithmId
import android.sun.security.x509.CertificateAlgorithmId
import android.sun.security.x509.CertificateExtensions
import android.sun.security.x509.CertificateIssuerName
import android.sun.security.x509.CertificateSerialNumber
import android.sun.security.x509.CertificateSubjectName
import android.sun.security.x509.CertificateValidity
import android.sun.security.x509.CertificateVersion
import android.sun.security.x509.CertificateX509Key
import android.sun.security.x509.KeyIdentifier
import android.sun.security.x509.PrivateKeyUsageExtension
import android.sun.security.x509.SubjectKeyIdentifierExtension
import android.sun.security.x509.X500Name
import android.sun.security.x509.X509CertImpl
import android.sun.security.x509.X509CertInfo
import android.util.Log
import io.github.muntashirakon.adb.AbsAdbConnectionManager
import io.github.muntashirakon.adb.AdbPairingRequiredException
import io.github.muntashirakon.adb.AdbStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android 11+ Wireless Debugging (TLS 1.3 + SPAKE2 pairing + mDNS random port discovery).
 * Used automatically as a fallback whenever traditional local TCP port 5555 is closed
 * (e.g. TCL / FFALCON / Android 11+ TVs whose Wireless Debugging uses random ports like 38139).
 */
object WirelessAdb {
    private const val TAG = "TvHome.WirelessAdb"
    private const val SERVICE_PAIRING = "_adb-tls-pairing._tcp."
    private const val SERVICE_CONNECT_TCP = "_adb._tcp."
    private const val SERVICE_CONNECT_TLS = "_adb-tls-connect._tcp."
    private const val KEY_FILE = "adb_tls.pk8"
    private const val CERT_FILE = "adb_tls.crt"

    interface ShellSession : Closeable {
        @Throws(IOException::class)
        fun shell(command: String): String
    }

    @Volatile
    private var manager: AcPlusAdbManager? = null

    private fun getManager(context: Context): AcPlusAdbManager {
        manager?.let { return it }
        synchronized(this) {
            manager?.let { return it }
            return AcPlusAdbManager(context.applicationContext).also { manager = it }
        }
    }

    /**
     * Discover the current Android 11+ Wireless Debugging connect port via mDNS
     * (`_adb-tls-connect._tcp`) and open a TLS 1.3 ADB session.
     * Returns null if not available or throws [AdbPairingRequiredException] if pairing is needed.
     */
    @JvmStatic
    @Throws(IOException::class)
    fun connectTls(context: Context, timeoutMs: Long = 5_000L): ShellSession? {
        if (Build.VERSION.SDK_INT < 30) return null
        val mgr = getManager(context)
        return try {
            val ok = mgr.connectTls(context.applicationContext, timeoutMs)
            if (!ok) return null
            object : ShellSession {
                override fun shell(command: String): String {
                    var stream: AdbStream? = null
                    try {
                        stream = mgr.openStream("shell:$command")
                        val input = stream.openInputStream()
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            if (out.size() + n > 1024 * 1024) throw IOException("ADB output too large")
                            out.write(buf, 0, n)
                        }
                        return out.toString("UTF-8")
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw IOException("ADB shell interrupted", e)
                    } finally {
                        try { stream?.close() } catch (_: Exception) {}
                    }
                }

                override fun close() {
                    try { mgr.disconnect() } catch (_: Exception) {}
                }
            }
        } catch (e: AdbPairingRequiredException) {
            throw IOException(Adb.MSG_PAIRING_REQUIRED, e)
        } catch (e: Exception) {
            Log.w(TAG, "connectTls failed: ${e.message}")
            null
        }
    }

    /**
     * Pair with the TV's Android 11+ Wireless Debugging using a 6-digit pairing code.
     * If [port] <= 0, automatically discovers the pairing port via mDNS (`_adb-tls-pairing._tcp`).
     */
    @JvmStatic
    fun pair(context: Context, port: Int, rawCode: String): Pair<Boolean, String> {
        if (Build.VERSION.SDK_INT < 30) {
            return false to "此电视系统低于 Android 11，不支持无线调试配对"
        }
        val code = rawCode.filter { it.isDigit() }
        if (code.length != 6) {
            return false to "请输入 6 位数字配对码"
        }
        val resolvedPort = if (port in 1..65535) {
            port
        } else {
            discoverPairingPort(context.applicationContext, 4_000L)
        }
        if (resolvedPort !in 1..65535) {
            return false to "未发现配对端口，请保持电视停留在「使用配对码配对设备」弹窗并手动填写端口号"
        }
        return try {
            val mgr = getManager(context)
            val ok = mgr.pair("127.0.0.1", resolvedPort, code)
            if (ok) {
                Log.i(TAG, "wireless ADB paired on 127.0.0.1:$resolvedPort")
                true to "无线调试配对成功！现在可以在电视上直接使用「设为主屏幕」「系统瘦身」与一键赋权"
            } else {
                false to "配对被拒绝，请核对 6 位配对码和端口号后重试"
            }
        } catch (e: Exception) {
            Log.w(TAG, "wireless ADB pairing failed on port $resolvedPort", e)
            false to "配对失败：${e.message ?: "请检查配对码与端口"}"
        }
    }

    /**
     * Discover candidate local TCP ADB ports (other than 5555) from system properties
     * (`service.adb.tcp.port`, `persist.adb.tcp.port`) and mDNS (`_adb._tcp.`, `_adb-tls-connect._tcp.`).
     * Covers TCL / FFALCON and other TVs whose ADB switch opens plain TCP ADB on a non-5555 port
     * (e.g. 38139) without requiring TLS pairing.
     */
    @JvmStatic
    fun discoverPlainPorts(context: Context): IntArray {
        val ports = LinkedHashSet<Int>()
        for (prop in arrayOf("service.adb.tcp.port", "persist.adb.tcp.port", "persist.tcl.adb.port")) {
            val v = getSystemProperty(prop)?.toIntOrNull()
            if (v != null && v in 1..65535 && v != 5555) ports.add(v)
        }
        val app = context.applicationContext
        val tcpMdns = discoverServicePort(app, SERVICE_CONNECT_TCP, 1_500L)
        if (tcpMdns in 1..65535 && tcpMdns != 5555) ports.add(tcpMdns)
        if (Build.VERSION.SDK_INT >= 30) {
            val tlsMdns = discoverServicePort(app, SERVICE_CONNECT_TLS, 1_500L)
            if (tlsMdns in 1..65535 && tlsMdns != 5555) ports.add(tlsMdns)
        }
        if (ports.isNotEmpty()) Log.i(TAG, "discovered candidate local ADB ports: $ports")
        return ports.toIntArray()
    }

    private fun getSystemProperty(name: String): String? = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val get = cls.getMethod("get", String::class.java, String::class.java)
        (get.invoke(null, name, "") as? String)?.trim()?.takeIf { it.isNotEmpty() }
    }.getOrNull()

    private fun discoverPairingPort(context: Context, timeoutMs: Long): Int =
        discoverServicePort(context, SERVICE_PAIRING, timeoutMs)

    private fun discoverServicePort(context: Context, serviceType: String, timeoutMs: Long): Int {
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return -1
        val foundPort = AtomicInteger(-1)
        val latch = CountDownLatch(1)
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {}
            override fun onServiceFound(service: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                nsd.resolveService(service, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {}
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val p = serviceInfo.port
                        if (p > 0 && foundPort.compareAndSet(-1, p)) {
                            latch.countDown()
                        }
                    }
                })
            }
            override fun onServiceLost(service: NsdServiceInfo) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { latch.countDown() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        return try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            foundPort.get()
        } catch (_: Exception) {
            -1
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
        }
    }

    private class AcPlusAdbManager(context: Context) : AbsAdbConnectionManager() {
        private val privKey: PrivateKey
        private val cert: Certificate

        init {
            setApi(Build.VERSION.SDK_INT)
            val keyFile = File(context.filesDir, KEY_FILE)
            val certFile = File(context.filesDir, CERT_FILE)
            val loaded = loadExisting(keyFile, certFile)
            if (loaded != null) {
                privKey = loaded.first
                cert = loaded.second
            } else {
                val gen = generateAndSave(keyFile, certFile)
                privKey = gen.first
                cert = gen.second
            }
        }

        override fun getPrivateKey(): PrivateKey = privKey
        override fun getCertificate(): Certificate = cert
        override fun getDeviceName(): String = "ACPlusTV"

        private fun loadExisting(keyFile: File, certFile: File): Pair<PrivateKey, Certificate>? {
            if (!keyFile.exists() || !certFile.exists()) return null
            return runCatching {
                val keyBytes = FileInputStream(keyFile).use { it.readBytes() }
                val pk = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyBytes))
                val cf = CertificateFactory.getInstance("X.509")
                val c = FileInputStream(certFile).use { cf.generateCertificate(it) }
                pk to c
            }.onFailure {
                Log.w(TAG, "stored TLS key unreadable, regenerating", it)
            }.getOrNull()
        }

        private fun generateAndSave(keyFile: File, certFile: File): Pair<PrivateKey, Certificate> {
            val kpg = KeyPairGenerator.getInstance("RSA")
            kpg.initialize(2048, SecureRandom.getInstance("SHA1PRNG"))
            val kp = kpg.generateKeyPair()

            val subject = "CN=ACPlusTV"
            val algorithmName = "SHA512withRSA"
            val expiryDate = System.currentTimeMillis() + 86_400_000L * 3650L
            val extensions = CertificateExtensions().apply {
                set("SubjectKeyIdentifier", SubjectKeyIdentifierExtension(KeyIdentifier(kp.public).identifier))
            }
            val x500Name = X500Name(subject)
            val notBefore = Date()
            val notAfter = Date(expiryDate)
            extensions.set("PrivateKeyUsage", PrivateKeyUsageExtension(notBefore, notAfter))
            val validity = CertificateValidity(notBefore, notAfter)

            val info = X509CertInfo().apply {
                set("version", CertificateVersion(2))
                set("serialNumber", CertificateSerialNumber(Random().nextInt() and Int.MAX_VALUE))
                set("algorithmID", CertificateAlgorithmId(AlgorithmId.get(algorithmName)))
                set("subject", CertificateSubjectName(x500Name))
                set("key", CertificateX509Key(kp.public))
                set("validity", validity)
                set("issuer", CertificateIssuerName(x500Name))
                set("extensions", extensions)
            }
            val x509 = X509CertImpl(info)
            x509.sign(kp.private, algorithmName)

            FileOutputStream(keyFile).use { it.write(kp.private.encoded) }
            FileOutputStream(certFile).use {
                val b64 = BASE64Encoder().encode(x509.encoded)
                val pem = "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
                it.write(pem.toByteArray(Charsets.US_ASCII))
            }
            return kp.private to x509
        }
    }
}
