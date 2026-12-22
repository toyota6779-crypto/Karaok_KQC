package vn.thanhnguyen.karaokekqc

import android.content.Context
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.Certificate
import java.security.cert.X509Certificate
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Generates and caches a local Root CA + LAN IP server certificate (<= 395 days for iOS compliance)
 * using an explicit BouncyCastleProvider instance to avoid Android's stripped-down built-in "BC" provider.
 */
object LocalCertManager {

    private const val STORE_PASS = "kqc-local-https"
    private const val CA_ALIAS = "kqc_root_ca"
    private const val CA_FILE = "kqc_ca.p12"
    private const val CA_CER_FILE = "kqc_ca.cer"
    private const val SRV_FILE = "kqc_srv.p12"
    private const val SRV_IP_FILE = "kqc_srv_ip.txt"
    private const val SRV_ALIAS = "kqc_server"

    @Volatile var lastError: String = ""
        private set

    private val bcProvider by lazy { BouncyCastleProvider() }

    data class SslBundle(
        val sslContext: SSLContext,
        val caDerBytes: ByteArray
    )

    fun loadOrCreate(context: Context, lanIp: String): SslBundle? {
        return try {
            lastError = ""
            val dir = context.filesDir
            val caStoreFile = File(dir, CA_FILE)
            val caCerFile = File(dir, CA_CER_FILE)
            val srvStoreFile = File(dir, SRV_FILE)
            val srvIpFile = File(dir, SRV_IP_FILE)

            val caKey: PrivateKey
            val caCert: X509Certificate
            if (caStoreFile.exists() && caCerFile.exists()) {
                val ks = KeyStore.getInstance("PKCS12")
                FileInputStream(caStoreFile).use { ks.load(it, STORE_PASS.toCharArray()) }
                caKey = ks.getKey(CA_ALIAS, STORE_PASS.toCharArray()) as PrivateKey
                caCert = ks.getCertificate(CA_ALIAS) as X509Certificate
            } else {
                val kp = generateRsa2048()
                caKey = kp.private
                caCert = buildRootCa(kp)
                savePkcs12(caStoreFile, CA_ALIAS, caKey, arrayOf(caCert))
                FileOutputStream(caCerFile).use { it.write(caCert.encoded) }
            }

            val savedIp = if (srvIpFile.exists()) srvIpFile.readText().trim() else ""
            val srvKeyStore = KeyStore.getInstance("PKCS12")
            val needNewLeaf = !srvStoreFile.exists() || savedIp != lanIp || isExpiringSoon(srvStoreFile)

            if (needNewLeaf) {
                val leafKp = generateRsa2048()
                val leafCert = buildServerCert(leafKp, caKey, caCert, lanIp)
                savePkcs12(srvStoreFile, SRV_ALIAS, leafKp.private, arrayOf(leafCert, caCert))
                srvIpFile.writeText(lanIp)
            }

            FileInputStream(srvStoreFile).use { srvKeyStore.load(it, STORE_PASS.toCharArray()) }
            val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            kmf.init(srvKeyStore, STORE_PASS.toCharArray())

            val sslContext = SSLContext.getInstance("TLS")
            sslContext.init(kmf.keyManagers, null, SecureRandom())

            SslBundle(sslContext = sslContext, caDerBytes = caCert.encoded)
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName + ": " + (e.message ?: "err")
            null
        }
    }

    fun readCaBytes(context: Context): ByteArray? {
        return try {
            val f = File(context.filesDir, CA_CER_FILE)
            if (f.exists()) f.readBytes() else null
        } catch (_: Exception) {
            null
        }
    }

    private fun isExpiringSoon(srvStoreFile: File): Boolean {
        return try {
            val ks = KeyStore.getInstance("PKCS12")
            FileInputStream(srvStoreFile).use { ks.load(it, STORE_PASS.toCharArray()) }
            val cert = ks.getCertificate(SRV_ALIAS) as? X509Certificate ?: return true
            val msLeft = cert.notAfter.time - System.currentTimeMillis()
            msLeft < 7L * 24L * 3600L * 1000L
        } catch (_: Exception) {
            true
        }
    }

    private fun generateRsa2048(): KeyPair {
        val gen = KeyPairGenerator.getInstance("RSA")
        gen.initialize(2048, SecureRandom())
        return gen.generateKeyPair()
    }

    private fun buildRootCa(kp: KeyPair): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600L * 1000L)
        val notAfter = Date(now + 3650L * 24L * 3600L * 1000L) // 10 years
        val subject = X500Name("CN=Karaoke KQC Local CA, O=Thanh Nguyen, C=VN")
        val serial = BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE)

        val builder = JcaX509v3CertificateBuilder(
            subject,
            serial,
            notBefore,
            notAfter,
            subject,
            kp.public
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(true))
        builder.addExtension(
            Extension.keyUsage,
            true,
            KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign)
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(bcProvider)
            .build(kp.private)
        val holder = builder.build(signer)
        return JcaX509CertificateConverter()
            .setProvider(bcProvider)
            .getCertificate(holder)
    }

    private fun buildServerCert(
        leafKp: KeyPair,
        caKey: PrivateKey,
        caCert: X509Certificate,
        lanIp: String
    ): X509Certificate {
        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600L * 1000L)
        // iOS requires TLS leaf certs <= 398 days; use 395 days for safety
        val notAfter = Date(now + 395L * 24L * 3600L * 1000L)
        val issuer = X500Name(caCert.subjectX500Principal.name)
        val subject = X500Name("CN=$lanIp, O=Karaoke KQC, C=VN")
        val serial = BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE)

        val builder = JcaX509v3CertificateBuilder(
            issuer,
            serial,
            notBefore,
            notAfter,
            subject,
            leafKp.public
        )
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(
            Extension.keyUsage,
            true,
            KeyUsage(KeyUsage.digitalSignature or KeyUsage.keyEncipherment)
        )
        builder.addExtension(
            Extension.extendedKeyUsage,
            false,
            ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth)
        )

        val names = mutableListOf(
            GeneralName(GeneralName.iPAddress, "127.0.0.1"),
            GeneralName(GeneralName.dNSName, "localhost")
        )
        if (lanIp.matches(Regex("""^\d{1,3}(\.\d{1,3}){3}$"""))) {
            names.add(GeneralName(GeneralName.iPAddress, lanIp))
        }
        builder.addExtension(
            Extension.subjectAlternativeName,
            false,
            GeneralNames(names.toTypedArray())
        )

        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider(bcProvider)
            .build(caKey)
        val holder = builder.build(signer)
        return JcaX509CertificateConverter()
            .setProvider(bcProvider)
            .getCertificate(holder)
    }

    private fun savePkcs12(file: File, alias: String, key: PrivateKey, chain: Array<Certificate>) {
        val ks = KeyStore.getInstance("PKCS12")
        ks.load(null, null)
        ks.setKeyEntry(alias, key, STORE_PASS.toCharArray(), chain)
        FileOutputStream(file).use { ks.store(it, STORE_PASS.toCharArray()) }
    }
}
