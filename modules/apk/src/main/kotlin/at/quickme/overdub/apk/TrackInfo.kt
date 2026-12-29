package at.quickme.overdub.apk

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the deployment server says about a track, for people who choose one. Nothing in it is
 * signed: what an app installs is checked against the signature of the files.
 *
 * @property title of the pull request, or the branch as long as there is none
 * @property changes the computer had some that are not in [commit], or has not pushed it
 * @property machine whose token it was published with
 * @property endedAt null while it goes on
 * @property patch when the update for the asked build was published, null if there is none
 */
@Serializable
data class TrackInfo(
    val name: String,
    val title: String = "",
    val pull: Int? = null,
    val commit: String = "",
    val changes: Boolean = false,
    val machine: String = "",
    val updatedAt: Long = 0,
    val endedAt: Long? = null,
    val apk: Apk? = null,
    val patch: Long? = null,
) {
    @Serializable data class Apk(val publishedAt: Long, val size: Long, val version: String)

    val isMain: Boolean
        get() = name == MAIN_TRACK

    /** Such as “PR #42”, or what the computer has said as long as there is none. */
    val label: String
        get() =
            when {
                isMain -> "Main"
                pull != null -> "PR #$pull"
                else -> title.ifEmpty { name }
            }

    companion object {
        // a later server may say more
        private val json = Json { ignoreUnknownKeys = true }

        fun list(text: String): List<TrackInfo> = json.decodeFromString(text)

        fun text(list: List<TrackInfo>): String = json.encodeToString(list)
    }
}
