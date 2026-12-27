package at.quickme.overdub.apk

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails

class ApkReleaseTest {
    private val keys =
        KeyPairGenerator.getInstance("EC")
            .apply { initialize(ECGenParameterSpec("secp256r1")) }
            .generateKeyPair()
    private val publicKey =
        Base64.getEncoder().encodeToString(keys.public.encoded.takeLast(65).toByteArray())
    private val release =
        ApkRelease(
            "org.test.dev",
            "staff",
            42,
            "2.0",
            26,
            3,
            "a".repeat(64),
            "b".repeat(64),
            100,
            abis = setOf("arm64-v8a"),
        )

    @Test
    fun `only the signed feed and a compatible upgrade qualify`() {
        val bytes = release.signed { data ->
            Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private)
                update(data)
                sign()
            }
        }
        assertEquals(release, ApkRelease.verify(bytes, publicKey))
        bytes[bytes.lastIndex] = 0
        assertFails { ApkRelease.verify(bytes, publicKey) }
        fun check(
            id: String = release.applicationId,
            channel: String = "staff",
            version: Long = 41,
            cert: String = release.certificate,
            sdk: Int = 37,
            abi: String = "arm64-v8a",
        ) = release.checkTarget(id, channel, version, cert, sdk, listOf(abi))
        check()
        assertFails { check(version = 42) }
        assertFails { check(version = 43) }
        assertFails { check(id = "org.other") }
        assertFails { check(channel = "main") }
        assertFails { check(cert = "c".repeat(64)) }
        assertFails { check(sdk = 25) }
        assertFails { check(abi = "x86") }
        assertFails { apkFeed(release.applicationId, "..") }
    }

    @Test
    fun `short long and damaged files are rejected`() {
        val file = kotlin.io.path.createTempFile().toFile()
        try {
            assertFails { "ab".byteInputStream().copyApk(file, 3) }
            assertFails { "abcd".byteInputStream().copyApk(file, 3) }
            "abc".byteInputStream().copyApk(file, 3)
            assertFails { release.checkFile(file) }
            release.copy(sha256 = ApkRelease.digest(file)).checkFile(file)
        } finally {
            file.delete()
        }
    }
}
