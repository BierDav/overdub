package at.quickme.overdub.gradle

import java.math.BigInteger
import java.net.URI
import java.net.URISyntaxException
import java.security.AlgorithmParameters
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.util.Base64
import org.gradle.api.GradleException

/** With the rule of `isPrivate` in the runtime. The app would only notice it in the store. */
internal fun checkServer(address: String) {
    if (address.isBlank()) return
    val uri =
        try {
            URI(address)
        } catch (_: URISyntaxException) {
            null
        }
    val isPrivate =
        "https".equals(uri?.scheme, ignoreCase = true) ||
            "http".equals(uri?.scheme, ignoreCase = true) && uri?.host in LOCAL
    if (
        uri?.host == null ||
            !isPrivate ||
            uri.port == 0 ||
            uri.port > MAX_PORT ||
            listOf(uri.rawUserInfo, uri.rawQuery, uri.rawFragment).any { it != null }
    )
        throw GradleException(
            "Overdub: server in overdub { } has to be an https address without ? and #, not " +
                "\"$address\". Only one on this computer can use http."
        )
}

/** For an address that [checkServer] takes. */
internal fun isLocal(address: String) = address.isNotBlank() && URI(address).host in LOCAL

private val LOCAL = setOf("localhost", "127.0.0.1", "[::1]", "10.0.2.2")
private const val MAX_PORT = 65535

/** A typing mistake in a key would only be noticed when the first update is refused. */
internal object PublicKeys {
    private const val SIZE = 65
    private const val HALF = 32
    private const val MAX = 8
    private const val UNCOMPRESSED = 4

    fun check(keys: List<String>) {
        for (key in keys) if (!isKey(key))
            fail("\"$key\" is not a public key of `overdub keygen`. It has 88 characters.")
        if (keys.size != keys.toSet().size) fail("the same key is there twice.")
        if (keys.size > MAX) fail("$MAX keys are the most an app takes.")
    }

    /** Whether it is a point on the curve P-256. */
    private fun isKey(key: String): Boolean {
        val point =
            try {
                Base64.getDecoder().decode(key)
            } catch (_: IllegalArgumentException) {
                return false
            }
        // the decoder of Java also takes a key whose end is missing, the one in the app does not
        if (Base64.getEncoder().encodeToString(point) != key) return false
        if (point.size != SIZE || point[0].toInt() != UNCOMPRESSED) return false
        val x = BigInteger(1, point.copyOfRange(1, 1 + HALF))
        val y = BigInteger(1, point.copyOfRange(1 + HALF, SIZE))
        val p = (P256.curve.field as ECFieldFp).p
        val right = x.pow(3) + P256.curve.a * x + P256.curve.b
        return x < p && y < p && (y * y - right).mod(p) == BigInteger.ZERO
    }

    private val P256: ECParameterSpec =
        AlgorithmParameters.getInstance("EC")
            .apply { init(ECGenParameterSpec("secp256r1")) }
            .getParameterSpec(ECParameterSpec::class.java)

    private fun fail(text: String): Nothing =
        throw GradleException("Overdub: publicKeys in overdub { }: $text")
}
