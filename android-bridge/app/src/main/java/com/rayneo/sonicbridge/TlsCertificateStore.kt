package com.rayneo.sonicbridge

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

data class TlsMaterial(
    val sslContext: SSLContext,
    val sha256Fingerprint: String,
    val lanIp: String,
)

object TlsCertificateStore {
    private const val STORE_FILE = "sonic_bridge_tls.p12"
    private const val META_IP_FILE = "sonic_bridge_tls_ip.txt"
    private const val ALIAS = "sonic_bridge"
    private val STORE_PASSWORD = charArrayOf('s', 'o', 'n', 'i', 'c', '_', 'b', 'r', 'i', 'd', 'g', 'e')

    fun detectLanIpv4(): String {
        return runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback || iface.isVirtual) continue
                val addresses = iface.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress
                        if (!host.isNullOrBlank()) return host
                    }
                }
            }
            "127.0.0.1"
        }.getOrDefault("127.0.0.1")
    }

    @Synchronized
    fun loadOrCreate(context: Context): TlsMaterial {
        val lanIp = detectLanIpv4()
        val storeFile = File(context.filesDir, STORE_FILE)
        val metaIpFile = File(context.filesDir, META_IP_FILE)
        val savedIp = if (metaIpFile.exists()) runCatching { metaIpFile.readText().trim() }.getOrNull() else null

        val keyStore = KeyStore.getInstance("PKCS12")
        val needsGenerate = !storeFile.exists() || (lanIp != "127.0.0.1" && savedIp != lanIp)

        if (needsGenerate) {
            generateAndSave(keyStore, storeFile, metaIpFile, lanIp)
        } else {
            runCatching {
                FileInputStream(storeFile).use { fis ->
                    keyStore.load(fis, STORE_PASSWORD)
                }
            }.onFailure {
                generateAndSave(keyStore, storeFile, metaIpFile, lanIp)
            }
        }

        val cert = keyStore.getCertificate(ALIAS) as X509Certificate
        val fingerprint = sha256Hex(cert.encoded)

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, STORE_PASSWORD)

        val sslContext = SSLContext.getInstance("TLS")
        sslContext.init(kmf.keyManagers, null, SecureRandom())

        return TlsMaterial(
            sslContext = sslContext,
            sha256Fingerprint = fingerprint,
            lanIp = lanIp,
        )
    }

    private fun generateAndSave(
        keyStore: KeyStore,
        storeFile: File,
        metaIpFile: File,
        lanIp: String,
    ) {
        val keyPairGen = KeyPairGenerator.getInstance("RSA")
        keyPairGen.initialize(2048, SecureRandom())
        val keyPair = keyPairGen.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 60 * 60 * 1000)
        val notAfter = Date(now + 365L * 3 * 24 * 60 * 60 * 1000)
        val serial = BigInteger(128, SecureRandom()).abs()
        val subject = X500Name("CN=SonicBridge")

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            keyPair.public,
        )

        val sanList = mutableListOf(
            GeneralName(GeneralName.iPAddress, "127.0.0.1"),
            GeneralName(GeneralName.dNSName, "localhost"),
        )
        if (lanIp != "127.0.0.1") {
            sanList.add(GeneralName(GeneralName.iPAddress, lanIp))
        }
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            GeneralNames(sanList.toTypedArray()),
        )

        val signer = JcaContentSignerBuilder("SHA256withRSA").build(keyPair.private)
        val cert: X509Certificate = JcaX509CertificateConverter().getCertificate(builder.build(signer))

        keyStore.load(null, STORE_PASSWORD)
        keyStore.setKeyEntry(ALIAS, keyPair.private, STORE_PASSWORD, arrayOf(cert))

        FileOutputStream(storeFile).use { fos ->
            keyStore.store(fos, STORE_PASSWORD)
        }
        metaIpFile.writeText(lanIp)
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
