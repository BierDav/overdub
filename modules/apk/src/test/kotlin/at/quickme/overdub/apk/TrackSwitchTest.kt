package at.quickme.overdub.apk

import kotlin.test.Test
import kotlin.test.assertEquals

class TrackSwitchTest {
    private fun apk(track: String, at: Long, vararg migrations: String) =
        ApkRelease(
            "org.test",
            track,
            2_000_000_000,
            "1.0",
            26,
            1,
            at.toString().padStart(64, '0'),
            "b".repeat(64),
            at,
            switchable = true,
            migrations = migrations.map { if ('=' in it) it else it.padStart(16, '0') }.toSet(),
        )

    private fun InstalledApk(apk: ApkRelease) =
        InstalledApk(apk.channel, apk.publishedAt, apk.sha256)

    private val old = apk("main", 10, "1")
    private val main = apk("main", 20, "1", "2")
    private val branch = apk("pr", 30, "1", "2")

    private fun plan(
        to: ApkRelease,
        from: ApkRelease,
        ran: Set<String> = from.migrations,
        patch: Long? = null,
        main: ApkRelease? = this.main,
    ) = TrackSwitch.plan(TrackInfo(to.channel, patch = patch), to, main, InstalledApk(from), ran)

    @Test
    fun `an APK replaces another one in every direction that the data allows`() {
        assertEquals(TrackSwitch.Install(branch, isOneWay = false), plan(branch, main))
        assertEquals(TrackSwitch.Install(main, isOneWay = false), plan(main, branch))
        assertEquals(TrackSwitch.Restart, plan(branch, branch))
        assertEquals(TrackSwitch.Blocked(old), plan(old, branch, main = old))
    }

    @Test
    fun `a branch with a migration says so before it runs`() {
        val new = apk("pr", 40, "1", "2", "3")
        assertEquals(TrackSwitch.Install(new, isOneWay = true), plan(new, main))
        assertEquals(TrackSwitch.Blocked(main), plan(main, new))
        // the phone has been there, and an older branch would find the same database
        assertEquals(TrackSwitch.Blocked(branch), plan(branch, main, ran = new.migrations))
        // nobody knows whether Main has it
        assertEquals(TrackSwitch.Install(new, isOneWay = true), plan(new, branch, main = null))
        assertEquals(TrackSwitch.Install(branch, isOneWay = false), plan(branch, main, main = null))
        val merged = apk("main", 50, "1", "2", "3")
        assertEquals(TrackSwitch.Install(merged, isOneWay = false), plan(merged, new))
    }

    @Test
    fun `a later version of the data can only be read by builds that have it`() {
        val before = apk("main", 1, "1", "sdk=9")
        val later = apk("pr", 2, "1", "sdk=10")
        assertEquals(
            TrackSwitch.Install(later, isOneWay = true),
            plan(later, before, main = before),
        )
        assertEquals(TrackSwitch.Blocked(before), plan(before, later))
        val without = apk("main", 3, "1")
        assertEquals(TrackSwitch.Blocked(without), plan(without, later))
        val main = apk("main", 4, "1", "sdk=11")
        assertEquals(TrackSwitch.Install(main, isOneWay = false), plan(main, later))
        assertEquals(TrackSwitch.Install(later, isOneWay = false), plan(later, before, main = main))
        val both = before.migrations + later.migrations
        assertEquals(TrackSwitch.Install(main, isOneWay = false), plan(main, later, ran = both))
    }

    @Test
    fun `an update is enough if it is as new as the APK, and Main is one restart away`() {
        assertEquals(TrackSwitch.Update, plan(branch, main, patch = 31))
        assertEquals(TrackSwitch.Install(branch, isOneWay = false), plan(branch, main, patch = 29))
        assertEquals(TrackSwitch.Restart, plan(main, old))
        assertEquals(TrackSwitch.Restart, plan(main, old, patch = 31), "it updates itself")
        // an APK of another branch would stay below the update
        assertEquals(TrackSwitch.Install(main, isOneWay = false), plan(main, branch, patch = 31))
        val other = apk("other", 25, "1", "2")
        assertEquals(TrackSwitch.Install(branch, isOneWay = false), plan(branch, other, patch = 31))
        val none = TrackInfo("pr")
        val from = InstalledApk(main)
        assertEquals(
            TrackSwitch.Nothing,
            TrackSwitch.plan(none, null, main, from, main.migrations),
        )
        assertEquals(
            TrackSwitch.Update,
            TrackSwitch.plan(none.copy(patch = 1), null, main, from, main.migrations),
        )
    }
}
