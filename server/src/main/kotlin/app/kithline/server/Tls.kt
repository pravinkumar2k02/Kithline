package app.kithline.server

import app.kithline.common.Bytes
import app.kithline.common.toHex
import java.math.BigInteger
import java.net.Inet4Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Date
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

const val TLS_ALIAS = "kithline"

class TlsIdentity(val keyStore: KeyStore, val password: CharArray, val sha256: String)

/**
 * Loads `tls.p12` from the data directory, or creates a self-signed certificate on first start.
 * Clients pin its fingerprint, so no certificate authority is involved. To use a CA-issued
 * certificate, replace the file (alias "kithline").
 */
object Tls {
    fun loadOrCreate(config: ServerConfig): TlsIdentity {
        val file = config.dataDir.resolve("tls.p12")
        val password = config.tlsKeystorePassword.toCharArray()
        val store = KeyStore.getInstance("PKCS12")
        if (Files.exists(file)) {
            Files.newInputStream(file).use { store.load(it, password) }
        } else {
            store.load(null, null)
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val certificate = selfSigned(pair, hosts(config))
            store.setKeyEntry(TLS_ALIAS, pair.private, password, arrayOf(certificate))
            Files.newOutputStream(file).use { store.store(it, password) }
        }
        val certificate = store.getCertificate(TLS_ALIAS) as X509Certificate
        return TlsIdentity(store, password, Bytes.sha256(certificate.encoded).toHex())
    }

    fun lanAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filterIsInstance<Inet4Address>()
            .filterNot { it.isLinkLocalAddress }
            .map { it.hostAddress }
    }.getOrDefault(emptyList())

    private fun hosts(config: ServerConfig) =
        (listOf("localhost", "127.0.0.1", "10.0.2.2") + lanAddresses() + config.tlsHosts).distinct()

    private fun selfSigned(pair: java.security.KeyPair, hosts: List<String>): X509Certificate {
        val name = X500Name("CN=Kithline self-hosted server")
        val now = Instant.now()
        val builder = JcaX509v3CertificateBuilder(
            name,
            BigInteger(1, Bytes.random(16)),
            Date.from(now.minus(1, ChronoUnit.DAYS)),
            Date.from(now.plus(3650, ChronoUnit.DAYS)),
            name,
            pair.public,
        )
        val alternatives = hosts.map {
            val isIp = it.all { c -> c.isDigit() || c == '.' } || ':' in it
            GeneralName(if (isIp) GeneralName.iPAddress else GeneralName.dNSName, it)
        }
        builder.addExtension(Extension.subjectAlternativeName, false, GeneralNames(alternatives.toTypedArray()))
        builder.addExtension(Extension.basicConstraints, true, BasicConstraints(false))
        builder.addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth))
        val signer = JcaContentSignerBuilder("SHA256withECDSA").build(pair.private)
        return JcaX509CertificateConverter().getCertificate(builder.build(signer))
    }
}
