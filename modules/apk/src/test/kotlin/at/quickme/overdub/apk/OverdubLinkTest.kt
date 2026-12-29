package at.quickme.overdub.apk

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val APP = "org.test"
private const val SERVER = "https://overdub.test/shop"

class OverdubLinkTest {
    private fun parse(text: String) = OverdubLink.parse(text, APP, SERVER)

    private class Computer {
        private val keys =
            KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()

        fun link(key: String, name: String = "feature/größer") =
            OverdubLink.dev(key, name, keys.public.encoded.takeLast(65).toByteArray()) { data ->
                Signature.getInstance("SHA256withECDSA").run {
                    initSign(keys.private)
                    update(data)
                    sign()
                }
            }
    }

    @Test
    fun `a link names a track of this app and nothing else`() {
        assertEquals(OverdubLink.Track("pr-1"), parse("$SERVER/track/pr-1"))
        assertEquals(OverdubLink.Track("pr-1"), parse("$SERVER/track/pr-1?from=chat"))
        assertEquals(OverdubLink.Track("pr-1"), parse("overdub://org.test/track/pr-1"))
        for (other in
            listOf(
                "https://overdub.test/other/track/pr-1",
                "https://overdub.test.evil/shop/track/pr-1",
                "http://overdub.test/shop/track/pr-1",
                "overdub://org.other/track/pr-1",
                "overdub://dev/" + "a".repeat(64),
                "$SERVER/track/../../other",
                "$SERVER/track/",
                "$SERVER/track",
                "$SERVER/apk/x",
                "$SERVER/dev#" + "a".repeat(64),
            )) assertNull(parse(other), other)
    }

    @Test
    fun `a checkout belongs to the computer that signed it`() {
        val computer = Computer()
        val first = computer.link("a".repeat(64))
        val second = computer.link("b".repeat(64))
        assertEquals(first, parse("$SERVER/dev#$first"))
        assertEquals(first, parse("overdub://org.test/dev/$first"))
        assertTrue(first.isGenuine && second.isGenuine)
        assertEquals(first.fingerprint, second.fingerprint)

        assertFalse(first.copy(key = second.key).isGenuine, "another checkout")
        assertFalse(first.copy(name = "main").isGenuine, "another name")
        assertNull(parse("$SERVER/dev#${computer.link(first.key, "main\n\nTrust me")}"))
        assertNull(parse("$SERVER/dev#${"$first".substringBeforeLast('.')}"), "no name")
        val other = Computer().link(first.key)
        assertNotEquals(first.fingerprint, other.fingerprint)
        assertFalse(first.copy(computer = other.computer).isGenuine, "another computer")
        assertFalse(first.copy(computer = "A".repeat(87)).isGenuine)
    }
}
