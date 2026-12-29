package at.quickme.overdub.apk

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue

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
    fun `release builds of one app replace each other in both directions`() {
        val main = release.copy(switchable = true, migrations = setOf("0123456789abcdef"))
        fun check(apk: ApkRelease, installed: Long) =
            apk.checkTarget(
                apk.applicationId,
                apk.channel,
                installed,
                apk.certificate,
                37,
                listOf("arm64-v8a"),
            )
        check(main, 42)
        assertFails("nothing else could replace it again") { check(main, 41) }
        assertFails { check(main, 43) }
        // clients of beta.5 refuse fields that they do not know, so nobody else gets them
        val old = release.payload().decodeToString()
        assertTrue(listOf("switchable", "migrations", "commit").none { it in old })
        assertFails { release.copy(migrations = setOf("no hash")) }
        assertFails { release.copy(migrations = setOf("sdk=-1")) }
    }

    @Test
    fun `every branch has a track of its own`() {
        assertEquals("fix-login", trackOf("fix-login"))
        val names = listOf("a/b", "a-b", "a.b", "/", "ä", "x".repeat(200)).map(::trackOf)
        assertEquals(names.size, names.toSet().size)
        for (name in names) assertEquals("apk/org.test/$name", apkFeed("org.test", name))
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
