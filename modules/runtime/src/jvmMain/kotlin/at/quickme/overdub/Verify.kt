package at.quickme.overdub

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec

/** What stands in front of the point in the X.509 form of every P-256 key. */
private val X509_START =
    byteArrayOf(
        *byteArrayOf(0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2a, 0x86.toByte(), 0x48),
        *byteArrayOf(0xce.toByte(), 0x3d, 0x02, 0x01, 0x06, 0x08, 0x2a, 0x86.toByte(), 0x48),
        *byteArrayOf(0xce.toByte(), 0x3d, 0x03, 0x01, 0x07, 0x03, 0x42, 0x00),
    )

internal actual fun verify(
    parts: List<ByteArray>,
    signature: ByteArray,
    publicKey: ByteArray,
): Boolean =
    try {
        val key =
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(X509_START + publicKey))
        with(Signature.getInstance("SHA256withECDSA")) {
            initVerify(key)
            parts.forEach(::update)
            verify(signature)
        }
    } catch (_: GeneralSecurityException) {
        // the signature is no DER, or the point is not on the curve
        false
    }

internal actual fun digest(bytes: ByteArray): String =
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
