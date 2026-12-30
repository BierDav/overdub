package at.quickme.overdub.ui

import at.quickme.overdub.apk.OverdubLink
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlin.test.*

class LinkTest {
    @Test
    fun `a signed link matches the CLI fingerprint and cannot be relabelled`() {
        val pair =
            KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        val link =
            OverdubLink.dev(
                "a".repeat(64),
                "music/player",
                pair.public.encoded.takeLast(65).toByteArray(),
            ) { data ->
                Signature.getInstance("SHA256withECDSA").run {
                    initSign(pair.private)
                    update(data)
                    sign()
                }
            }
        val server = "https://example.org/app/dev#"
        var persisted = ""
        val state = DevServers { persisted = it }
        assertFalse(state.review(server + link.copy(name = "other"), ""))
        assertTrue(state.review(server + link, ""))
        val pending = assertNotNull(state.pending)
        assertEquals(link.fingerprint, pending.identity)
        assertFalse(state.known(pending))
        // Knowing the checkout does not establish trust in the computer that signed a link.
        val controls = Controls(DevServers(), pending.key)
        controls.review(server + link, "")
        assertEquals(Page.Trust, controls.page)
        state.connect()
        val reopened = DevServers(persisted)
        assertNull(reopened.active)
        assertTrue(reopened.known(pending))
        assertEquals("music/player", reopened.saved.single().name)
    }
}
