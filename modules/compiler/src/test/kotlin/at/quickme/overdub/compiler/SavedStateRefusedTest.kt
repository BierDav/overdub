package at.quickme.overdub.compiler

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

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
            operator fun <T> get(key: String): T? = null
            operator fun <T> set(key: String, value: T?) = Unit
            fun <T> getStateFlow(key: String, initialValue: T): T = initialValue
            fun <T> getLiveData(key: String): List<T> = emptyList()
        }
        // FILE: Compose.kt
        package androidx.lifecycle.viewmodel.compose
        import androidx.compose.runtime.saveable.*
        import androidx.lifecycle.SavedStateHandle
        fun <T : Any> SavedStateHandle.saveable(key: String, saver: Saver<T, out Any> = autoSaver(), init: () -> T): T = init()
        // FILE: Core.kt
        package androidx.core.os
        fun bundleOf(vararg pairs: Pair<String, Any?>) = pairs.size
        // MODULE: app(android)
        import androidx.compose.runtime.saveable.*
        import androidx.lifecycle.SavedStateHandle
        import androidx.lifecycle.viewmodel.compose.saveable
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
        val app = Modules(old)
        app.compileHost()
        if (!Compiler.isReleased) app.forgetSavedEntries()
        return app.tryUpdate(new).also { assertNotEquals("", it, "not refused: $code") }
    }

    private fun assertRefused(what: String, code: String, isOldOnly: Boolean = true) {
        val reason = refused(code)
        assertContains(reason, "$what, which the update adds or changes")
        assertContains(reason, "App.kt:")
        val (old, new) = versions(app(code))
        if (!isOldOnly) assertContains(refusal(old, new), what)
        // Only a new store build can also run the update that saves the entry.
        else if (!Compiler.isReleased)
            assertFalse("Android cannot" in assertUpdateMatchesNative(old, new))
    }

    @Test
    fun `an entry of an enum in rememberSaveable`() {
        assertRefused(
            "rememberSaveable saves a value of Mode",
            "@Composable fun Screen() { val mode by rememberSaveable { mutableStateOf(Mode.A) }; mode.name }",
        )
        for (value in
            listOf(
                "arrayListOf(Mode.A, \"text\")",
                "mutableStateOf<Any>(Mode.A)",
                "first()",
                "run { first() }",
                "other!!",
            )) assertRefused(
            "rememberSaveable saves a value of Mode",
            """
            fun first(): Any = Mode.A
            val other: Any? = Mode.A
            @Composable fun Screen() { val now = <<1|2>>; rememberSaveable { $value } }
            """,
        )
    }

    /** These pass on the value as it is, or a part of it. */
    @Test
    fun `an entry with a saver of one's own`() {
        for (saver in
            listOf(
                "auto",
                "autoSaver<Mode>()",
                "Modes",
                "other",
                "computed",
                "chosen",
                "made()",
                "if (now == 1) auto else names",
                "remember { auto }",
            )) assertRefused(
            "rememberSaveable saves a value of Mode",
            """
            val auto = autoSaver<Mode>()
            val other = auto
            val computed get() = auto
            val chosen = if (Same.A.ordinal == 0) autoSaver<Mode>() else auto
            fun made() = other
            val names = Saver<Mode, String>({ it.name }, { Mode.valueOf(it) })
            object Modes : Saver<Mode, List<Mode>> {
                override fun SaverScope.save(value: Mode) = listOf(value)
                override fun restore(value: List<Mode>) = value[0]
            }
            @Composable fun Screen() { val now = <<1|2>>; rememberSaveable(saver = $saver) { Mode.A } }
            """,
        )
    }

    @Test
    fun `an entry that a saver passes on`() {
        for (saver in
            listOf(
                "Saver<Form, Mode>({ it.mode }, { Form(it, \"\") })",
                "listSaver<Form, Any>({ listOf(it.mode, it.text) }, { Form(it[0] as Mode, it[1] as String) })",
                "mapSaver<Form>({ if (it.text == \"\") mapOf(\"mode\" to it.mode) else emptyMap() }, { null })",
                "mapSaver<Form>({ if (it.text == \"\") return@mapSaver mapOf(\"mode\" to it.mode); emptyMap() }, { null })",
                "mapSaver<Form>({ val all = mapOf(\"mode\" to it.mode); all }, { null })",
                "mapSaver<Form>(SaverScope::modeOf, { null })",
                "mapSaver<Form>({ buildMap { put(\"mode\", it.mode) } }, { null })",
                "mapSaver<Form>({ HashMap<String, Any?>().apply { this[\"mode\"] = it.mode } }, { null })",
                "listSaver<Form, Any>({ buildList { if (it.text == \"\") add(it.mode) } }, { null })",
                "mapSaver<Form>(local, { null })",
                "mapSaver<Form>(kept, { null })",
                "mapSaver<Form>({ mapOf<String, Any?>() + (\"mode\" to it.mode) }, { null })",
                "mapSaver<Form>({ mapOf(\"mode\" to it.mode, \"text\" to it.text) }, { Form(it[\"mode\"] as Mode, \"\") })",
            )) assertRefused(
            "aver saves a value of Mode",
            """
                fun SaverScope.modeOf(form: Form): Map<String, Any?> = mapOf("mode" to form.mode)
                val kept: SaverScope.(Form) -> Map<String, Any?> = { mapOf("mode" to it.mode) }
                fun saver(): Any {
                    val now = <<1|2>>
                    val local: SaverScope.(Form) -> Map<String, Any?> = { mapOf("mode" to it.mode) }
                    return $saver
                }
                """,
        )
    }

    @Test
    fun `an entry for a view model or an activity`() {
        for (call in
            listOf(
                "SavedStateHandle()[\"mode\"] = Mode.A",
                "SavedStateHandle().saveable(\"mode\") { Mode.A }",
                "SavedStateHandle().getStateFlow(\"mode\", Mode.A)",
                // it saves what one sets there later
                "SavedStateHandle().getLiveData<Mode>(\"mode\")",
                "SavedStateHandle(mapOf(\"mode\" to Mode.A, \"text\" to \"\"))",
                "bundleOf(\"text\" to \"\", \"mode\" to Mode.A)",
            )) assertRefused("saves a value of Mode", "fun save() { val now = <<1|2>>; $call }")
    }

    @Test
    fun `an object that is Serializable`() {
        assertRefused(
            "rememberSaveable saves a value of Filter",
            "@Composable fun Screen() = rememberSaveable { mutableStateOf(listOf(Filter(\"\"))) }",
            isOldOnly = false,
        )
        assertRefused(
            "putSerializable saves a value of Filter",
            "fun save(to: android.os.Bundle) = to.putSerializable(\"filter\", Filter(\"\"))",
            isOldOnly = false,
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
        object Names : Saver<Mode, String> {
            override fun SaverScope.save(value: Mode) = value.name
            override fun restore(value: String) = Mode.valueOf(value)
        }
        fun pick(isMode: Boolean): Any = if (isMode) Mode.A else "ok"
        fun pickList(isMode: Boolean): Any = if (isMode) listOf(Mode.A) else "ok"
        fun put(to: SavedStateHandle, isMode: Boolean) {
            to["text"] = pick(isMode) as? String
            to["is"] = pick(isMode) is Mode
            to["list"] = pickList(isMode) as? String
            val picked = pick(isMode)
            if (picked is String) to["text"] = picked
            var x: Any = Mode.A
            x = "two"
            to["text"] = x
        }
        fun read(from: SavedStateHandle) = from.get<Mode>("mode")?.name
        val names = Saver<Mode, String>({ it.name }, { Mode.valueOf(it) })
        fun form() = listSaver<Form, Any>({ listOf(it.mode.name, it.text) }, { Form(Mode.valueOf(it[0] as String), it[1] as String) })
        @Composable fun Screen(mode: Mode, plain: Plain) {
            rememberSaveable(mode) { mutableStateOf(text(mode)) }
            rememberSaveable(stateSaver = names) { mutableStateOf(mode) }
            rememberSaveable(saver = form()) { Form(mode, plain.text) }
            rememberSaveable(stateSaver = Names) { mutableStateOf(mode) }
            rememberSaveable { mutableStateOf(Same.B) }
            rememberSaveable { Kept("a") }
        }
        fun save(mode: Mode, to: SavedStateHandle) { to["mode"] = mode.name; bundleOf("mode" to mode.name, "same" to Same.A) }
        """

    @Test
    fun `other values`() {
        val (old, new) = versions(app(harmless))
        assertUpdateMatchesNative(old, new)
        val app = Modules(old)
        app.compileHost()
        if (!Compiler.isReleased) app.forgetSavedEntries()
        val report = app.compileUpdate(new)
        assertContains(report, "note: App.kt:10: Android cannot keep an entry of Mode")
    }

    /** Each list has the one before twice. Without a memory, the last one would take for ever. */
    @Test
    fun `lists of lists`() {
        val lists = (1..40).joinToString("; ") { "val l$it = listOf<Any>(l${it - 1}, l${it - 1})" }
        val (old, new) =
            versions(
                app(
                    """val l0 = listOf<Any>("x"); $lists
                    fun save(to: SavedStateHandle) { val now = <<1|2>>; to["all"] = l40 }"""
                )
            )
        assertUpdateMatchesNative(old, new)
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

    @Test
    fun `a note for an object that is Parcelable`() {
        val (old, new) =
            versions(
                app(
                    "class Parcel(val text: String<<|, val more: Int = 1>>) : android.os.Parcelable"
                )
            )
        val report = assertUpdateMatchesNative(old, new)
        assertContains(report, "Parcel is Parcelable, and the update adds or changes it")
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
        if (!Compiler.isReleased) app.forgetSavedEntries()
        val reason = app.compilePatch(app("b"), full = true, expectSuccess = false)
        assertContains(reason, "set saves a value of Mode, which the update adds or changes")
    }
}
