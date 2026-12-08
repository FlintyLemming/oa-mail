package moe.flinty.oamail.connection

import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Date
import javax.security.auth.x500.X500Principal
import okhttp3.tls.HeldCertificate
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.ExtendedKeyUsage
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.KeyPurposeId
import org.bouncycastle.asn1.x509.KeyUsage
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

internal object TestCertificates {
    val provider = BouncyCastleProvider()
    val ca = HeldCertificate.Builder().commonName("test-ca").certificateAuthority(2).build()

    class Entry(val keyPair: KeyPair, val chain: List<X509Certificate>)

    fun leaf(
        eku: String? = "1.3.6.1.5.5.7.3.2",
        start: Long = System.currentTimeMillis() - 60_000,
        end: Long = System.currentTimeMillis() + 3_600_000,
        issuer: HeldCertificate = ca,
        rsa: Boolean = false,
        isCa: Boolean = false,
        usage: Int = KeyUsage.digitalSignature,
    ): Entry {
        val pair = KeyPairGenerator.getInstance(if (rsa) "RSA" else "EC").apply {
            initialize(if (rsa) 2048 else 256)
        }.generateKeyPair()
        val builder = JcaX509v3CertificateBuilder(
            issuer.certificate.subjectX500Principal,
            BigInteger(128, SecureRandom()), Date(start), Date(end),
            X500Principal("CN=test-client"), pair.public,
        ).addExtension(Extension.basicConstraints, true, BasicConstraints(isCa))
            .addExtension(Extension.keyUsage, true, KeyUsage(usage))
            .addExtension(Extension.authorityKeyIdentifier, false,
                org.bouncycastle.cert.jcajce.JcaX509ExtensionUtils().createAuthorityKeyIdentifier(issuer.keyPair.public))
        if (eku != null) builder.addExtension(
            Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.getInstance(
                org.bouncycastle.asn1.ASN1ObjectIdentifier(eku),
            )),
        )
        val signer = JcaContentSignerBuilder("SHA256withECDSA").setProvider(provider)
            .build(issuer.keyPair.private)
        val cert = JcaX509CertificateConverter().setProvider(provider).getCertificate(builder.build(signer))
        return Entry(pair, listOf(cert, issuer.certificate))
    }

    fun rolloverLeaf(): Entry {
        val rollover = HeldCertificate.Builder().commonName("test-ca").certificateAuthority(0)
            .signedBy(ca).build()
        return leaf(issuer = rollover)
    }

    fun rfc5280CriticalExtensionsLeaf(): Entry {
        val now = System.currentTimeMillis()
        val caPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val caPrincipal = X500Principal("CN=constrained-ca")
        val constraints = org.bouncycastle.asn1.x509.NameConstraints(
            arrayOf(org.bouncycastle.asn1.x509.GeneralSubtree(
                org.bouncycastle.asn1.x509.GeneralName(org.bouncycastle.asn1.x509.GeneralName.dNSName, "archive.example"),
            )),
            null,
        )
        val caBuilder = JcaX509v3CertificateBuilder(
            caPrincipal, BigInteger(128, SecureRandom()), Date(now - 60_000), Date(now + 3_600_000),
            caPrincipal, caPair.public,
        ).addExtension(Extension.basicConstraints, true, BasicConstraints(1))
            .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.keyCertSign or KeyUsage.cRLSign))
            .addExtension(Extension.nameConstraints, true, constraints)
        val caSigner = JcaContentSignerBuilder("SHA256withECDSA").setProvider(provider).build(caPair.private)
        val constrainedCa = JcaX509CertificateConverter().setProvider(provider).getCertificate(caBuilder.build(caSigner))

        val leafPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
        val policies = org.bouncycastle.asn1.x509.CertificatePolicies(
            org.bouncycastle.asn1.x509.PolicyInformation(org.bouncycastle.asn1.ASN1ObjectIdentifier("1.3.6.1.4.1.55555.1")),
        )
        val leafBuilder = JcaX509v3CertificateBuilder(
            caPrincipal, BigInteger(128, SecureRandom()), Date(now - 60_000), Date(now + 3_600_000),
            X500Principal("CN=test-client"), leafPair.public,
        ).addExtension(Extension.basicConstraints, true, BasicConstraints(false))
            .addExtension(Extension.keyUsage, true, KeyUsage(KeyUsage.digitalSignature))
            .addExtension(Extension.extendedKeyUsage, false, ExtendedKeyUsage(KeyPurposeId.id_kp_clientAuth))
            .addExtension(Extension.certificatePolicies, true, policies)
        val leafCert = JcaX509CertificateConverter().setProvider(provider).getCertificate(leafBuilder.build(caSigner))
        return Entry(leafPair, listOf(leafCert, constrainedCa))
    }

    fun p12(vararg entries: Pair<String, Entry>, certificateOnly: Boolean = false): ByteArray {
        val password = "fixture-password".toCharArray()
        try {
            val store = KeyStore.getInstance("PKCS12", provider).apply { load(null, password) }
            entries.forEach { (alias, entry) ->
                store.setKeyEntry(alias, entry.keyPair.private, password, entry.chain.toTypedArray())
            }
            if (certificateOnly) store.setCertificateEntry("certificate-only", ca.certificate)
            return ByteArrayOutputStream().use { output ->
                store.store(output, password)
                output.toByteArray()
            }
        } finally {
            password.fill('\u0000')
        }
    }
}
