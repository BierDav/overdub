package at.quickme.overdub.apk

/** @property publishedAt 0 if it came another way, such as by hand */
data class InstalledApk(val track: String, val publishedAt: Long, val sha256: String)

/** How the installed app gets to a track. */
sealed interface TrackSwitch {
    /** The installed APK is the right one, only without the updates of another track. */
    data object Restart : TrackSwitch

    /** The installed APK stays, and the updates of the track make the difference. */
    data object Update : TrackSwitch

    /**
     * @property isOneWay Main does not know its database, or may not, so there is no way back for
     *   now
     */
    data class Install(val release: ApkRelease, val isOneWay: Boolean) : TrackSwitch

    /** The database on the phone is newer than the target knows. It would crash or lose data. */
    data class Blocked(val release: ApkRelease) : TrackSwitch

    /** Nothing on the track is for this app. */
    data object Nothing : TrackSwitch

    companion object {
        /**
         * @param offered the signed APK of the [target], if it has one
         * @param main that of Main, null if nobody knows it
         * @param migrations all that have ever run on the data of this phone
         */
        fun plan(
            target: TrackInfo,
            offered: ApkRelease?,
            main: ApkRelease?,
            installed: InstalledApk,
            migrations: Set<String>,
        ): TrackSwitch {
            // made for the APK of Main or of its own track, and could also fit to that of another
            val patch = target.patch?.takeIf { installed.track in setOf(MAIN_TRACK, target.name) }
            return when {
                // what is newer on Main comes as a normal update afterwards
                target.isMain && installed.track == MAIN_TRACK -> Restart
                patch != null && patch >= (offered?.publishedAt ?: 0) -> Update
                offered == null -> Nothing
                offered.sha256 == installed.sha256 -> Restart
                !offered.migrations.containsAll(migrations) -> Blocked(offered)
                else -> {
                    val home = if (target.isMain) offered else main
                    val isOneWay =
                        // without Main, everything that is new here could be new there as well
                        if (home == null) !migrations.containsAll(offered.migrations)
                        else !home.migrations.containsAll(migrations + offered.migrations)
                    Install(offered, isOneWay)
                }
            }
        }
    }
}
