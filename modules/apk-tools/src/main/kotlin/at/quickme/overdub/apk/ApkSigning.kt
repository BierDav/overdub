package at.quickme.overdub.apk

import com.android.apksig.ApkSigner
import java.io.ByteArrayInputStream
import java.io.File
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.X509Certificate

/** The key that Android knows an app by. Opens a keystore in PKCS12 or JKS. */
class ApkSigning(keystore: ByteArray, password: String, alias: String, keyPassword: String) {
    private val key: PrivateKey
    private val chain: List<X509Certificate>

    init {
        val store = KeyStore.getInstance(KeyStore.getDefaultType())
        store.load(ByteArrayInputStream(keystore), password.toCharArray())
        key =
            requireNotNull(store.getKey(alias, keyPassword.toCharArray()) as? PrivateKey) {
                "The keystore has no key $alias"
            }
        chain = store.getCertificateChain(alias).map { it as X509Certificate }
    }

    /** As Android and [ApkRelease.certificate] know it. */
    val certificate: String =
        MessageDigest.getInstance("SHA-256").digest(chain.first().encoded).toHexString()

    /** Replaces whatever signature [from] has. */
    fun sign(from: File, to: File) = readable {
        val signer = ApkSigner.SignerConfig.Builder("overdub", key, chain).build()
        ApkSigner.Builder(listOf(signer))
            .setInputApk(from)
            .setOutputApk(to)
            .setOtherSignersSignaturesPreserved(false)
            .setV4SigningEnabled(false)
            .build()
            .sign()
    }
}
