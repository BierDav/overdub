package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

/** What an update cannot put into a `Bundle` of Android. */
class SavedStateRefusedTest {
    /** As much of Android and its libraries as these programs need. */
    private fun app(code: String, isAndroid: Boolean = true) =
        """
        // PLAIN: android
        // FILE: Android.kt
        ${if (isAndroid) "package android.os" else "package other"}
        class Bundle { fun putSerializable(key: String, value: java.io.Serializable?) = Unit }
        interface Parcelable
        // FILE: Saveable.kt
        package androidx.compose.runtime.saveable
        import androidx.compose.runtime.*
        interface SaverScope { fun canBeSaved(value: Any): Boolean }
        interface Saver<Original, Saveable : Any> {
            fun SaverScope.save(value: Original): Saveable?
            fun restore(value: Saveable): Original?
        }
        fun <Original, Saveable : Any> Saver(save: SaverScope.(Original) -> Saveable?, restore: (Saveable) -> Original?) =
            object : Saver<Original, Saveable> {
                override fun SaverScope.save(value: Original) = save.invoke(this, value)
                override fun restore(value: Saveable) = restore.invoke(value)
            }
        private val Auto = Saver<Any?, Any>({ it }, { it })
        fun <T> autoSaver(): Saver<T, Any> = Auto as Saver<T, Any>
        fun <Original, Saveable> listSaver(save: SaverScope.(Original) -> List<Saveable>, restore: (List<Saveable>) -> Original?): Saver<Original, Any> =
            Saver({ ArrayList(save(it)) }, { restore(it as List<Saveable>) })
        fun <T> mapSaver(save: SaverScope.(T) -> Map<String, Any?>, restore: (Map<String, Any?>) -> T?): Saver<T, Any> =
            Saver({ HashMap(save(it)) }, { restore(it as Map<String, Any?>) })
        @Composable fun <T : Any> rememberSaveable(vararg inputs: Any?, saver: Saver<T, out Any> = autoSaver(), key: String? = null, init: () -> T): T = init()
        @Composable fun <T> rememberSaveable(vararg inputs: Any?, stateSaver: Saver<T, out Any>, key: String? = null, init: () -> MutableState<T>): MutableState<T> = init()
        // FILE: Handle.kt
        package androidx.lifecycle
        class SavedStateHandle(val values: Map<String, Any?> = emptyMap()) {
            operator fun <T> set(key: String, value: T?) = Unit
            fun <T> getStateFlow(key: String, initialValue: T): T = initialValue
        }
        // FILE: Core.kt
        package androidx.core.os
        fun bundleOf(vararg pairs: Pair<String, Any?>) = pairs.size
        // MODULE: app(android)
        import androidx.compose.runtime.saveable.*
        import androidx.lifecycle.SavedStateHandle
        import androidx.core.os.bundleOf
        enum class Mode { A, B<<|, C>> }
        enum class Same { A, B }
        data class Filter(val text: String<<|, val more: Int = 1>>) : java.io.Serializable
        data class Kept(val text: String) : java.io.Serializable
        data class Plain(val text: String<<|, val more: Int = 1>>)
        data class Form(val mode: Mode, val text: String)
        $code
        fun result() = <<"a"|"b">>
        """
            .trimIndent()

    private fun refused(code: String): String {
        val (old, new) = versions(app(code))
        return refusal(old, new)
    }

    private fun assertRefused(what: String, code: String) {
        val reason = refused(code)
        assertContains(reason, "$what, which the update adds or changes")
        assertContains(reason, "App.kt:")
    }

    @Test
    fun `an entry of an enum in rememberSaveable`() {
        assertRefused(
            "rememberSaveable saves a value of Mode",
            "@Composable fun Screen() { val mode by rememberSaveable { mutableStateOf(Mode.A) }; mode.name }",
        )
    }

    @Test
    fun `an entry that a saver passes on`() {
        for (saver in
            listOf(
                "Saver<Form, Mode>({ it.mode }, { Form(it, \"\") })",
                "listSaver<Form, Any>({ listOf(it.mode, it.text) }, { Form(it[0] as Mode, it[1] as String) })",
                "mapSaver<Form>({ mapOf(\"mode\" to it.mode, \"text\" to it.text) }, { Form(it[\"mode\"] as Mode, \"\") })",
            )) assertRefused("aver saves a value of Mode", "fun saver() = $saver")
    }

    @Test
    fun `an entry for a view model or an activity`() {
        for (call in
            listOf(
                "SavedStateHandle()[\"mode\"] = Mode.A",
                "SavedStateHandle().getStateFlow(\"mode\", Mode.A)",
                "SavedStateHandle(mapOf(\"mode\" to Mode.A, \"text\" to \"\"))",
                "bundleOf(\"text\" to \"\", \"mode\" to Mode.A)",
            )) assertRefused("saves a value of Mode", "fun save() { $call }")
    }

    @Test
    fun `an object that is Serializable`() {
        assertRefused(
            "rememberSaveable saves a value of Filter",
            "@Composable fun Screen() = rememberSaveable { mutableStateOf(listOf(Filter(\"\"))) }",
        )
        assertRefused(
            "putSerializable saves a value of Filter",
            "fun save(to: android.os.Bundle) = to.putSerializable(\"filter\", Filter(\"\"))",
        )
        assertRefused(
            "rememberSaveable saves a value of Mode",
            """class Kind(val all: List<Mode>) : java.io.Serializable
            @Composable fun Screen() = rememberSaveable { Kind(listOf(Mode.A)) }""",
        )
    }

    private val harmless =
        """
        fun text(mode: Mode) = mode.name
        val names = Saver<Mode, String>({ it.name }, { Mode.valueOf(it) })
        fun form() = listSaver<Form, Any>({ listOf(it.mode.name, it.text) }, { Form(Mode.valueOf(it[0] as String), it[1] as String) })
        @Composable fun Screen(mode: Mode, plain: Plain) {
            rememberSaveable(mode) { mutableStateOf(text(mode)) }
            rememberSaveable(stateSaver = names) { mutableStateOf(mode) }
            rememberSaveable(saver = form()) { Form(mode, plain.text) }
            rememberSaveable { mutableStateOf(Same.B) }
            rememberSaveable { Kept("a") }
        }
        fun save(mode: Mode, to: SavedStateHandle) { to["mode"] = mode.name; bundleOf("mode" to mode.name, "same" to Same.A) }
        """

    @Test
    fun `other values`() {
        val (old, new) = versions(app(harmless))
        val report = assertUpdateMatchesNative(old, new)
        assertContains(report, "note: App.kt:9: Android cannot keep an entry of Mode")
    }

    /** Compose saves there what it gets, and only for the same process. */
    @Test
    fun `without Android`() {
        val (old, new) =
            versions(
                app(
                    "@Composable fun Screen() = rememberSaveable { mutableStateOf(Mode.A) }",
                    isAndroid = false,
                )
            )
        assertFalse("Android cannot" in assertUpdateMatchesNative(old, new))
    }

    /** A full update replaces every class. */
    @Test
    fun `in a full update`() {
        fun app(text: String) =
            """
            import androidx.lifecycle.SavedStateHandle
            enum class Mode { A, B }
            fun save(to: SavedStateHandle) { to["mode"] = Mode.A }
            fun result(): String { save(SavedStateHandle()); return "$text" }
            // FILE: Handle.kt
            package androidx.lifecycle
            class SavedStateHandle { operator fun <T> set(key: String, value: T?) = Unit }
            // FILE: Bundle.kt
            package android.os
            class Bundle
            """
        val app = Build(app("a"))
        app.compileHost()
        val reason = app.compilePatch(app("b"), full = true, expectSuccess = false)
        assertContains(reason, "set saves a value of Mode, which the update adds or changes")
    }
}
