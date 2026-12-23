package at.quickme.overdub

import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** An update comes over the network: whatever arrives, the app has to go on. */
class LoaderTest {
    private object Host : OverdubHost() {
        override val hostId = "host"
        override val nFns = 1

        override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("not needed")

        override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int) =
            error("not needed")
    }

    private object OtherBuild : OverdubHost() {
        override val hostId = "other"
        override val nFns = 1

        override fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int) = error("not needed")

        override suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int) =
            error("not needed")
    }

    private val payload = PAYLOAD.hexToByteArray()
    private val signed = SignedUpdate(SIGNATURE.hexToByteArray(), payload).toByteArray()

    @AfterTest fun uninstall() = Overdub.uninstall(force = true)

    @Test
    fun aSignedUpdateRuns() {
        Overdub.install(Overdub.open(signed, KEY, Host))
        assertEquals("patched", overdubCall(0))
        assertEquals("1.4.0", Overdub.active?.label)
        Overdub.uninstall()
        assertNull(Overdub.active)
    }

    @Test
    fun anUpdateWithoutSignatureIsRefused() {
        assertFailsWith<PatchError> { Overdub.open(payload, KEY, Host) }
        assertFailsWith<PatchError> {
            Overdub.open(SignedUpdate(ByteArray(0), payload).toByteArray(), KEY, Host)
        }
    }

    @Test
    fun anotherKeyIsRefused() {
        assertFailsWith<PatchError> { Overdub.open(signed, OTHER_KEY, Host) }
        assertFailsWith<PatchError> { Overdub.open(signed, "not Base64!", Host) }
        assertFailsWith<PatchError> { Overdub.open(signed, "AAAA", Host) }
    }

    @Test
    fun everyChangedByteOfASignedUpdateIsNoticed() {
        for (i in signed.indices) {
            val changed = signed.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFailsWith<PatchError>("byte $i") { Overdub.open(changed, KEY, Host) }
        }
    }

    @Test
    fun anUpdateForAnotherBuildIsRefused() {
        val e = assertFailsWith<PatchError> { Overdub.open(signed, KEY, OtherBuild) }
        assertContains(e.message.orEmpty(), "for app build host, this is other")
    }

    @Test
    fun anUpdateThatIsCutOffIsRefused() {
        for (n in payload.indices) assertFailsWith<PatchError>("$n bytes") {
            Overdub.parse(payload.copyOf(n), Host)
        }
        for (n in signed.indices) assertFailsWith<PatchError>("$n bytes") {
            Overdub.open(signed.copyOf(n), KEY, Host)
        }
        assertFailsWith<PatchError> { Overdub.parse(payload + 0, Host) }
    }

    @Test
    fun classesAndKeysThatCannotBeRightAreRefused() {
        assertEquals(3, Overdub.parse(classes(-1, 0, 1), Host).classes.size)
        for (supers in listOf(listOf(1, -1), listOf(0), listOf(-1, 7), listOf(-2))) assertFailsWith<
            PatchError
        >(
            "$supers"
        ) {
            Overdub.parse(classes(*supers.toIntArray()), Host)
        }
        for (keys in listOf(-1, 1_000_000_000)) assertFailsWith<PatchError>("$keys") {
            Overdub.parse(classes(-1, keys = keys), Host)
        }
    }

    /** An update with nothing but classes that have these super classes and interfaces. */
    private fun classes(vararg supers: Int, keys: Int = 1): ByteArray {
        val out = ArrayList<Byte>()
        fun u(n: Int) {
            var x = n
            while (x ushr 7 != 0) {
                out += (x and 127 or 128).toByte()
                x = x ushr 7
            }
            out += x.toByte()
        }
        fun v(vararg n: Int) = n.forEach { u((it shl 1) xor (it shr 31)) }
        fun str(s: String) {
            u(s.length)
            s.forEach { u(it.code) }
        }
        out += "OVD1".encodeToByteArray().toList()
        v(Op.FORMAT)
        str("host")
        str("1.4.0")
        v(1)
        str("Name")
        v(0, supers.size) // long numbers, classes
        for (s in supers) if (s < 0) v(0, s, 0, 0, 0, 0, 0) else v(0, s, 1, s, 0, 0, 0, 0)
        v(0, keys, 0, 0, -1, -1, -1, -1) // functions, keys, static values, entries, known keys
        v(0, 0, 0, 0) // values to set again, live, texts, groups
        return out.toByteArray()
    }

    @Test fun damageNeverEndsInAnotherException() = damage(payload)

    @Test fun damagedClassesNeverEndInAnotherException() = damage(classes(-1, 0, 1, -1, 3))

    private fun damage(payload: ByteArray) {
        val random = Random(1)
        repeat(20_000) {
            val damaged = payload.copyOf()
            repeat(random.nextInt(1, 6)) {
                damaged[random.nextInt(damaged.size)] = random.nextInt().toByte()
            }
            try {
                Overdub.parse(damaged, Host)
            } catch (_: PatchError) {
                // what the app expects
            }
        }
    }

    @Test
    fun anUpdateTellsWhatItIsFor() {
        assertEquals("host" to "1.4.0", Overdub.describe(signed))
        assertEquals("host" to "1.4.0", Overdub.describe(payload))
    }

    private companion object {
        /** One function that returns "patched" and replaces function 0 of the app. */
        const val PAYLOAD =
            "4f5644310804686f737405312e342e3002077061746368656400000200000002000a0a0000e80100" +
                "00080002000000020406000000020d00000000000000000000000000000000000000000000000000" +
                "0000"
        const val SIGNATURE =
            "304402207fa2212722feea9d077329af1ce9f8586b2739c3375cb48f8877587a83ecac6a02204d38" +
                "05869a134c9ba2e12639cc6b86a5481ef1f08b29b1960030e5eab5fce1b2"
        const val KEY =
            "BO7mZpvhi6N1VE5X5AMZ6fZFYNRqXuSEgGRsjYRfxLFXjV/TxnvEeuSho1VBPbFHIz1lZi6FS0Xt70WXo6jnNDs="
        const val OTHER_KEY =
            "BGsX0fLhLEJH+Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT+NC4v4af5uO5+tKfA+eFivOM1drMV7Oy7ZAaDe/UfU="
    }
}
