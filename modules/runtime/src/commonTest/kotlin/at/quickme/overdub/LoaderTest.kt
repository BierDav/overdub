package at.quickme.overdub

import at.quickme.overdub.op.Op
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** An update comes over the network: whatever arrives, the app has to go on. */
@OptIn(OverdubCompilerApi::class)
class LoaderTest {
    private object Host : TestHost()

    private object OtherBuild : TestHost("other")

    private object Core : TestHost("core 1") {
        override val part
            get() = ":core"
    }

    /** Knows `:core` only through this one. */
    private object Feature : TestHost("feature 1") {
        override val part
            get() = ":feature"

        override val uses
            get() = listOf(Core)
    }

    private object App : TestHost() {
        override val uses
            get() = listOf(Feature)
    }

    private val payload = Signed.payload(1)
    private val signed = Signed.update(1)

    @AfterTest fun uninstall() = Overdub.uninstall(force = true)

    @Test
    fun aSignedUpdateRuns() {
        Overdub.install(Overdub.open(signed, listOf(Signed.KEY), Host))
        assertEquals("patched", overdubCall(0))
        assertEquals("1.4.1", Overdub.active?.label)
        Overdub.uninstall()
        assertNull(Overdub.active)
    }

    @Test
    fun anUpdateWithoutSignatureIsRefused() {
        assertFailsWith<PatchError> { Overdub.open(payload, listOf(Signed.KEY), Host) }
        assertFailsWith<PatchError> {
            Overdub.open(
                SignedUpdate(ByteArray(0), 1, payload).toByteArray(),
                listOf(Signed.KEY),
                Host,
            )
        }
    }

    @Test
    fun anotherKeyIsRefused() {
        assertFailsWith<PatchError> { Overdub.open(signed, listOf(Signed.OTHER_KEY), Host) }
        assertFailsWith<PatchError> { Overdub.open(signed, listOf("not Base64!"), Host) }
        assertFailsWith<PatchError> { Overdub.open(signed, listOf("AAAA"), Host) }
    }

    @Test
    fun everyChangedByteOfASignedUpdateIsNoticed() {
        for (i in signed.indices) {
            val changed = signed.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFailsWith<PatchError>("byte $i") {
                Overdub.open(changed, listOf(Signed.KEY), Host)
            }
        }
    }

    @Test
    fun anUpdateForAnotherBuildIsRefused() {
        val e = assertFailsWith<PatchError> { Overdub.open(signed, listOf(Signed.KEY), OtherBuild) }
        assertContains(e.message.orEmpty(), "for app build host, this is other")
    }

    @Test
    fun anUpdateThatIsCutOffIsRefused() {
        for (n in payload.indices) assertFailsWith<PatchError>("$n bytes") {
            Overdub.parse(payload.copyOf(n), Host)
        }
        for (n in signed.indices) assertFailsWith<PatchError>("$n bytes") {
            Overdub.open(signed.copyOf(n), listOf(Signed.KEY), Host)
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

    @Test
    fun anUpdateReachesOtherModules() {
        assertFalse(overdubCheckIn(Core, 0))
        Overdub.install(Overdub.parse(modules(":core" to "core 1", ":feature" to "feature 1"), App))
        assertEquals("Name", overdubCallIn(Core, 0))
        assertTrue(overdubCheckIn(Core, 0))
        assertFalse(overdubCheckIn(Feature, 0))
        assertFalse(overdubCheck(0))
        Overdub.uninstall()
        assertFalse(overdubCheckIn(Core, 0))
    }

    @Test
    fun anUpdateForAnotherBuildOfAModuleIsRefused() {
        val others =
            listOf(
                modules(":core" to "core 2", ":feature" to "feature 1"),
                modules(":core" to "core 1"),
                modules(":core" to "core 1", ":feature" to "feature 1", ":new" to "new 1"),
            )
        val names = listOf(":core", ":feature", ":new")
        for ((update, name) in others.zip(names)) {
            val e = assertFailsWith<PatchError> { Overdub.parse(update, App) }
            assertContains(e.message.orEmpty(), "another build of the module $name")
        }
    }

    @Test
    fun damagedModulesNeverEndInAnotherException() =
        damage(modules(":core" to "core 1", ":feature" to "feature 1"), App)

    /** Replaces the first function of the first of these modules, which returns `Name`. */
    private fun modules(vararg builds: Pair<String, String>) = update {
        v(0, 0, 1) // long numbers, classes, functions
        v(0, 0, 0, 1, 0, 5, Op.LDS, 0, 0, Op.RTO, 0, 0, 0)
        v(0, 0, 1, 1 shl Op.PART, 0, -1, -1, -1, -1)
        v(0, Op.HAS_PARTS, 0, 0, 0, 0) // values to set again, live, texts, groups, files, places
        v(builds.size)
        for ((name, id) in builds) {
            str(name)
            str(id)
        }
    }

    private class Update {
        val out = ArrayList<Byte>()

        private fun u(n: Int) {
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
    }

    /** An update for the build `host` with one string, `Name`. */
    private fun update(rest: Update.() -> Unit) =
        Update()
            .apply {
                out += "OVD1".encodeToByteArray().toList()
                v(Op.FORMAT)
                str("host")
                str("1.4.0")
                v(1)
                str("Name")
                rest()
            }
            .out
            .toByteArray()

    /** An update with nothing but classes that have these super classes and interfaces. */
    private fun classes(
        vararg supers: Int,
        keys: Int = 1,
        files: List<Triple<String, String, ByteArray>> = emptyList(),
    ) = update {
        v(0, supers.size) // long numbers, classes
        for (s in supers) if (s < 0) v(0, s, 0, 0, 0, 0, 0, 0) else v(0, s, 1, s, 0, 0, 0, 0, 0)
        v(0, keys, 0, 0, -1, -1, -1, -1) // functions, keys, static values, entries, known keys
        v(0, 0, 0, 0) // values to set again, live, texts, groups
        v(files.size)
        for ((path, name, content) in files) {
            str(path)
            str(name)
            v(0, content.size) // not needed on the disk
            out += content.toList()
        }
        v(0) // places
    }

    private fun file(path: String, name: String, content: String) =
        Triple(path, name, content.encodeToByteArray())

    @Test
    fun filesAreThereAsLongAsTheUpdateIs() {
        val first = Overdub.parse(classes(files = listOf(file("a.png", "1/a.png", "one"))), Host)
        val second = Overdub.parse(classes(files = listOf(file("a.png", "2/a.png", "two"))), Host)
        assertFalse(first.isEmpty)
        Overdub.install(first)
        assertEquals("one", UpdateResources.at("a.png")?.read()?.decodeToString())
        Overdub.install(second)
        assertEquals("two", UpdateResources.at("a.png")?.read()?.decodeToString())
        // a picture of the first one may still be on the screen
        assertEquals("one", UpdateResources.named("1/a.png")?.read()?.decodeToString())
        // without a name of its own it is one that the update removes
        val third = Overdub.parse(classes(files = listOf(file("a.png", "", ""))), Host)
        assertFalse(third.isEmpty)
        Overdub.install(third)
        assertEquals(true, UpdateResources.at("a.png")?.isRemoved)
        assertNull(UpdateResources.named(""))
        Overdub.uninstall()
        assertNull(UpdateResources.at("a.png"))
        assertNull(UpdateResources.named("a.png"))
    }

    @Test
    fun aDamagedFileIsRefused() {
        val whole = classes(files = listOf(file("a.png", "1/a.png", "0123456789")))
        assertEquals(10, Overdub.parse(whole, Host).files.single().size)
        val size = whole.size - 12
        // longer than the update, longer than an update can be, and less than nothing
        for (wrong in listOf(11, 63, -1)) assertFailsWith<PatchError>("$wrong bytes") {
            val damaged =
                whole.copyOf().also { it[size] = (wrong shl 1 xor (wrong shr 31)).toByte() }
            Overdub.parse(damaged, Host)
        }
        for (n in whole.indices) assertFailsWith<PatchError>("$n bytes") {
            Overdub.parse(whole.copyOf(n), Host)
        }
        damage(whole)
    }

    @Test fun damageNeverEndsInAnotherException() = damage(payload)

    @Test fun damagedClassesNeverEndInAnotherException() = damage(classes(-1, 0, 1, -1, 3))

    private fun damage(payload: ByteArray, host: OverdubHost = Host) {
        val random = Random(1)
        repeat(20_000) {
            val damaged = payload.copyOf()
            repeat(random.nextInt(1, 6)) {
                damaged[random.nextInt(damaged.size)] = random.nextInt().toByte()
            }
            try {
                Overdub.parse(damaged, host)
            } catch (_: PatchError) {
                // what the app expects
            }
        }
    }

    @Test
    fun anUpdateTellsWhatItIsFor() {
        assertEquals("host" to "1.4.1", Overdub.describe(signed))
        assertEquals("host" to "1.4.1", Overdub.describe(payload))
    }

    @Test
    fun anUpdateWithoutContentIsEmpty() {
        val nothing = Overdub.parse(Overdub.nothing("host"), Host)
        assertTrue(nothing.isEmpty)
        Overdub.install(nothing)
        assertFalse(overdubCheck(0))
        assertFalse(Overdub.parse(payload, Host).isEmpty)
    }
}
