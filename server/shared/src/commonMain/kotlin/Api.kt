package at.quickme.overdub.console

import kotlinx.serialization.Serializable

/** Who is signed in, and how others can sign in. */
@Serializable
data class Session(
    val name: String? = null,
    /** Git accounts that came with the sign-in, such as `github.com/jane`. */
    val accounts: List<String> = emptyList(),
    /** The name of the sign-in provider, null if the server has none. */
    val provider: String? = null,
)

/** How a rollout proceeds. Every step includes those before it. */
@Serializable
data class Plan(val steps: List<Step>, val stop: Stop = Stop()) {
    /** What is wrong with it, for people. Null if nothing is. */
    fun problem(): String? {
        val percents = steps.mapNotNull { it.percent }
        return when {
            steps.isEmpty() || steps.last().percent != EVERYBODY -> "The last step has to be 100 %."
            steps.any { it.percent == null && it.groups.isEmpty() } ->
                "Every step needs a share or a group."
            percents.any { it !in 1..EVERYBODY } -> "A share is between 1 and 100 %."
            percents.zipWithNext().any { (a, b) -> a >= b } ->
                "Every share has to be larger than the one before."
            steps.any { it.hours !in 0..MAX_HOURS } -> "A step takes at most 90 days."
            steps.any { s -> s.groups.any { !WORD.matches(it) } } ||
                stop.signals.keys.any { !WORD.matches(it) } ->
                "Groups and signals are words of a-z, 0-9 and -."
            stop.failed !in 0.0..100.0 || stop.devices < 0 || stop.signals.values.any { it <= 0 } ->
                "A limit is out of range."
            else -> null
        }
    }

    companion object {
        const val EVERYBODY = 100
        private const val MAX_HOURS = 90 * 24
        val WORD = Regex("[a-z0-9][a-z0-9-]{0,39}")

        val DEFAULT =
            Plan(
                listOf(
                    Step(percent = 1, hours = 24),
                    Step(percent = 10, hours = 24),
                    Step(percent = 50, hours = 24),
                    Step(percent = 100, hours = 24),
                )
            )
    }
}

/**
 * @property percent the share of all devices, null for a step with only [groups]
 * @property hours how long it takes at least
 * @property approval it starts only when somebody says so
 */
@Serializable
data class Step(
    val percent: Int? = null,
    val groups: List<String> = emptyList(),
    val hours: Int = 24,
    val approval: Boolean = false,
)

/**
 * When a rollout pauses by itself.
 *
 * @property failed more than this share of the devices went back, in percent, and at least three
 * @property devices so many need to have it before the next step, and before signals are compared
 * @property signals how often one may come with the update, compared to without it: 1.5 is at most
 *   half as much more, 0.8 at least four fifths
 */
@Serializable
data class Stop(
    val failed: Double = 2.0,
    val devices: Int = 20,
    val signals: Map<String, Double> = emptyMap(),
)

@Serializable
enum class State {
    RUNNING,
    /** For somebody to allow the next step. */
    WAITING,
    PAUSED,
    /** Everybody gets it. */
    DONE,
    /** A newer one took its place before it was done. */
    REPLACED,
    /** Taken back. */
    UNDONE;

    val isActive: Boolean
        get() = this == RUNNING || this == WAITING || this == PAUSED
}

@Serializable
data class App(
    val id: String,
    val name: String,
    /** Such as `github.com/jane/shop`. */
    val repository: String? = null,
    val publicKey: String = "",
    val plan: Plan = Plan.DEFAULT,
    /** Where messages go when a rollout needs somebody. Only there if the app is read alone. */
    val hook: String = "",
    /** Seen in the last 30 days. */
    val devices: Int = 0,
    val rollouts: List<Rollout> = emptyList(),
    val releases: List<Release> = emptyList(),
    val tokens: List<Token> = emptyList(),
    /** Those of branches that go on. */
    val tracks: List<Track> = emptyList(),
    /** The newest one first. */
    val keys: List<KeyCopy> = emptyList(),
)

/**
 * The signing keys, encrypted. The server cannot open them, so it only knows what they claim.
 *
 * @property publicKeys of the keys that it should have
 */
@Serializable data class KeyCopy(val createdAt: Long, val who: String, val publicKeys: List<String>)

/** Copies of an app that was disconnected. They stay for 30 days. */
@Serializable
data class RemovedKeys(
    val id: String,
    val app: String,
    val removedAt: Long,
    val removedBy: String,
    val copies: List<KeyCopy>,
)

/**
 * Builds of a branch next to Main, for whoever chooses them.
 *
 * @property changes the computer had some that are not in [commit], or has not pushed it
 * @property machine the token that published it
 */
@Serializable
data class Track(
    val branch: String,
    val name: String,
    val title: String = "",
    val pull: Int? = null,
    val commit: String = "",
    val changes: Boolean = false,
    val machine: String = "",
    val updatedAt: Long = 0,
)

/** A build of the app that is in use, or whose manifest is in the repository. */
@Serializable
data class Release(
    val build: String,
    val name: String? = null,
    val target: String? = null,
    val devices: Int = 0,
)

/** @property tracksOnly for a computer that builds branches. It can publish nothing to Main. */
@Serializable
data class Token(
    val id: String,
    val name: String,
    val createdAt: Long,
    val usedAt: Long?,
    val tracksOnly: Boolean = false,
)

@Serializable data class NewToken(val name: String)

@Serializable
data class Rollout(
    val id: String,
    val app: String,
    val title: String,
    val state: State,
    val plan: Plan,
    val step: Int,
    val stepSince: Long,
    val createdAt: Long,
    val createdBy: String,
    /** Why it paused, or what it waits for. */
    val reason: String? = null,
    val track: String = "main",
    /** On builds that it is for, seen in the last 30 days. */
    val eligible: Int = 0,
    /** Have run it. */
    val devices: Int = 0,
    val worked: Int = 0,
    val failed: Int = 0,
    /**
     * What devices return to if somebody takes it back, empty for the shipped app. Null if nobody
     * can.
     */
    val undo: String? = null,
    val builds: List<BuildResult> = emptyList(),
    val crashes: List<Crash> = emptyList(),
    val signals: List<Signal> = emptyList(),
    /** Why the last message about it has not arrived. */
    val undelivered: String? = null,
    val events: List<Event> = emptyList(),
    /** How many ran it, from the beginning to now. */
    val history: List<Point> = emptyList(),
) {
    val failedPercent: Double
        get() = if (devices == 0) 0.0 else failed * 100.0 / devices
}

@Serializable
data class BuildResult(
    val build: String,
    val name: String,
    val platform: String?,
    val size: Int,
    val eligible: Int,
    val devices: Int,
    val failed: Int,
)

@Serializable data class Crash(val trace: String, val devices: Int, val lastAt: Long)

/** How often a signal came per check-in, with the update and without it. */
@Serializable
data class Signal(val name: String, val with: Double?, val without: Double?, val limit: Double?)

@Serializable data class Event(val at: Long, val who: String?, val text: String)

@Serializable data class Point(val at: Long, val devices: Int, val failed: Int)

/** A repository of the signed-in user. */
@Serializable
data class Repository(
    val id: String,
    val name: String,
    /** Of Overdub, by the manifests in it. Empty if it does not use Overdub. */
    val releases: List<String> = emptyList(),
    /** The app that it is already connected to. */
    val app: String? = null,
)

@Serializable data class Repositories(val list: List<Repository>, val problems: List<String>)

@Serializable
data class AppSettings(
    val name: String,
    val publicKey: String,
    val plan: Plan = Plan.DEFAULT,
    val repository: String? = null,
    /** See [App.hook]. Empty for none, and null leaves it as it is. */
    val hook: String? = null,
)

/**
 * What somebody saw when they resumed it or went on, so that they never allow something else.
 *
 * @property stepSince changes whenever somebody resumes it, so it is another one in the next pause.
 */
@Serializable data class Seen(val step: Int, val plan: Plan, val stepSince: Long)

@Serializable data class Name(val name: String)

@Serializable data class Problem(val message: String)
