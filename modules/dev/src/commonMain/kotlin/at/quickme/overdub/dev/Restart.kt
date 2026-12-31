package at.quickme.overdub.dev

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue

/** What `rememberSaveable` holds, in the form that Compose saves it. */
internal typealias SavedValues = Map<String, List<Any?>>

/**
 * Starts the whole UI again if an update replaces classes. Objects of the old ones may be anywhere,
 * so `remember` loses everything, but `rememberSaveable` can keep what consists of plain values.
 */
internal class Restart(saved: SavedValues?, private val canBeSaved: (Any) -> Boolean) {
    /**
     * Compose looks for saved values by a key that has the hash of this in it. It must not change.
     */
    class Start(val registry: SaveableStateRegistry) {
        override fun hashCode() = 0

        override fun equals(other: Any?) = this === other
    }

    /** Another one starts the UI again. The UI has to notice that, so it is a state. */
    var start by mutableStateOf(start(saved))
        private set

    private fun start(saved: SavedValues?) = Start(SaveableStateRegistry(saved, canBeSaved))

    fun save(): SavedValues = start.registry.performSave()

    /**
     * While the old code still runs, because the app can have savers. Null if one of them fails.
     */
    fun plainValues(): SavedValues? =
        try {
            @Suppress("UNCHECKED_CAST")
            plainIn(save()) as SavedValues
        } catch (_: Throwable) {
            null
        }

    fun startAgain(saved: SavedValues?) {
        start = start(saved)
    }

    @Composable
    fun Content(content: @Composable () -> Unit) {
        val start = start
        key(start) {
            CompositionLocalProvider(LocalSaveableStateRegistry provides start.registry, content)
        }
    }
}

/** The platform keeps its values too, for example while Android rotates the screen. */
@Composable
internal fun rememberRestart(): Restart {
    val platform = LocalSaveableStateRegistry.current
    val canBeSaved = { value: Any -> platform?.canBeSaved(value) ?: true }
    return rememberSaveable(
        saver = Saver({ it.save().ifEmpty { null } }, { Restart(it, canBeSaved) })
    ) {
        Restart(null, canBeSaved)
    }
}

/**
 * The same without all objects that can be of a replaced class. Null takes their place, which
 * starts only that value again and keeps the order of the others.
 */
private fun plainIn(values: Map<*, *>): Map<Any?, Any?> = values.mapValues { (_, all) ->
    (all as List<*>).map(::plainOrNull)
}

private fun plainOrNull(value: Any?): Any? =
    when {
        isPlain(value) -> value
        // rememberSaveableStateHolder has such values for each page that is not on the screen.
        value is Map<*, *> && value.values.all(::isPage) ->
            value.filterKeys(::isPlain).mapValues { plainIn(it.value as Map<*, *>) }
        else -> null
    }

private fun isPage(value: Any?) = value is Map<*, *> && value.values.all { it is List<*> }

private fun isPlain(value: Any?): Boolean =
    when (value) {
        null,
        is String,
        is Boolean,
        is Char,
        is Number -> true
        is List<*> -> value.all(::isPlain)
        is Map<*, *> -> value.all { isPlain(it.key) && isPlain(it.value) }
        is MutableState<*> -> isPlain(value.value)
        // What navigation saves. Both are the same class on Android.
        else -> value::class.qualifiedName in BUNDLES
    }

private val BUNDLES = setOf("android.os.Bundle", "androidx.savedstate.SavedState")
