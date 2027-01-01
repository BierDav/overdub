@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.loc
import at.quickme.overdub.compiler.codegen.sha
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.IrConstructorCall
import org.jetbrains.kotlin.ir.expressions.IrGetEnumValue
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.FqName

/**
 * The annotations of a module that the app can read while it runs, such as `@GET("songs")` of
 * Retrofit or `@JavascriptInterface` of Android. They are in the classes of the installed app, and
 * an update cannot change those.
 *
 * Only for the JVM and Android, because Kotlin/Native has no way to read them.
 */
internal class Annotations(files: List<IrFile>, private val host: IrClass) {
    class Annotated(val declaration: IrDeclaration, val hash: String)

    /** By the key of the declaration. */
    val all = LinkedHashMap<String, Annotated>()

    /** Everything that is declared, with or without annotations. */
    val declared = HashMap<String, IrDeclaration>()

    init {
        val visitor =
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitDeclaration(declaration: IrDeclarationBase) {
                    if (declaration === host) return
                    if (declaration is IrClass && declaration.isInsideCode()) return
                    keyOf(declaration)?.let { key ->
                        declared[key] = declaration
                        val text = visible(declaration)
                        if (text != "") all[key] = Annotated(declaration, sha(text))
                        val values = (declaration as? IrClass)?.let(::defaults).orEmpty()
                        if (values != "") all[DEFAULTS + key] = Annotated(declaration, sha(values))
                    }
                    super.visitDeclaration(declaration)
                }
            }
        for (f in files) f.acceptChildrenVoid(visitor)
    }

    private fun keyOf(d: IrDeclaration): String? =
        when (d) {
            is IrClass -> "class " + Keys.cls(d).removeSuffix("'")
            is IrFunction -> if (d.isFakeOverride || d.isInsideCode()) null else "fun " + Keys.fn(d)
            is IrProperty -> if (d.isFakeOverride) null else "val " + Keys.prop(d)
            is IrEnumEntry -> "entry " + Keys.cls(d.parentAsClass).removeSuffix("'") + "." + d.name
            else -> null
        }

    private fun visible(d: IrDeclaration): String =
        when (d) {
            is IrFunction ->
                (listOf(text(d)) + d.parameters.map(::text)).let { all ->
                    if (all.all { it == "" }) "" else all.joinToString("|")
                }
            is IrProperty -> {
                val ofField = d.backingField?.let(::text).orEmpty()
                text(d) + if (ofField == "") "" else "field $ofField"
            }
            else -> text(d)
        }

    /** `annotation class Get(val path: String = "/")`: each `@Get` without a path has this one. */
    private fun defaults(c: IrClass): String =
        if (c.kind != ClassKind.ANNOTATION_CLASS || !c.isVisible()) ""
        else
            c.primaryConstructor?.parameters.orEmpty().joinToString("") { p ->
                p.defaultValue?.let { "${p.name}=${it.expression.dump()}" }.orEmpty()
            }

    private fun text(x: IrAnnotationContainer) =
        x.annotations.filter { it.isVisible() }.map { it.dump() }.sorted().joinToString("")

    companion object {
        /**
         * What has an annotation in [c], a class inside of code. Reflection still finds those of
         * members that it only inherits.
         */
        fun of(c: IrClass): IrDeclaration? =
            (listOf(c) + c.declarations.filterNot { it.isFakeOverride }).find { d ->
                partsOf(d).any { x -> x.annotations.any { it.isVisible() } }
            }

        /** Everything in [d] that can have annotations of its own. */
        fun partsOf(d: IrDeclaration): List<IrAnnotationContainer> =
            when (d) {
                is IrFunction -> listOf(d) + d.parameters
                is IrProperty ->
                    listOfNotNull(d, d.backingField) +
                        listOfNotNull(d.getter, d.setter).flatMap(::partsOf)
                else -> listOf(d)
            }

        /** Can the app read it while it runs, and does somebody do that? */
        private fun IrConstructorCall.isVisible() = symbol.owner.parentAsClass.isVisible()

        private fun IrClass.isVisible(): Boolean {
            val c = this
            if (isForCompilers(c)) return false
            val retention = c.getAnnotation(FqName("kotlin.annotation.Retention"))
            if (retention == null) {
                val java = c.getAnnotation(FqName("java.lang.annotation.Retention"))
                if (java != null) return "RUNTIME" in java.dump()
                return c.origin != IrDeclarationOrigin.IR_EXTERNAL_JAVA_DECLARATION_STUB
            }
            val value = retention.arguments.firstOrNull() as? IrGetEnumValue
            return value == null || value.symbol.owner.name.asString() == "RUNTIME"
        }

        /**
         * They tell something to a compiler or its plugin, but many forget to say so with
         * `@Retention`. The same goes for an annotation that one of these [MARKERS] makes to such a
         * one, for example an own set of previews, or a scope of Dagger. Others say nothing about
         * that, such as `@Keep`.
         */
        private fun isForCompilers(c: IrClass): Boolean =
            isOfCompilers(c) ||
                c.annotations.any {
                    val a = it.symbol.owner.parentAsClass
                    a.name.asString() in MARKERS && isOfCompilers(a)
                }

        private fun isOfCompilers(c: IrClass): Boolean {
            val name = c.kotlinFqName.asString()
            return FOR_COMPILERS.any { name.startsWith(it) }
        }

        /** In front of the key of an annotation class, for its default values. */
        const val DEFAULTS = "defaults of "

        private val MARKERS =
            setOf(
                "ComposableTargetMarker",
                "DslMarker",
                "InheritableSerialInfo",
                "IntDef",
                "LongDef",
                "MapKey",
                "MetaSerializable",
                "Preview",
                "Qualifier",
                "RequiresOptIn",
                "Scope",
                "SerialInfo",
                "StringDef",
            )

        private val FOR_COMPILERS =
            listOf(
                "kotlin.",
                "java.lang.",
                "kotlinx.",
                "androidx.compose.",
                "androidx.annotation.",
                "androidx.room.",
                "org.jetbrains.",
                "org.koin.",
                "dev.zacsweers.metro.",
                "me.tatarka.inject.",
                "com.squareup.anvil.",
                "javax.inject.",
                "jakarta.inject.",
                "dagger.",
                "de.jensklingenberg.ktorfit.",
                "at.quickme.overdub.",
            )
    }
}

/** What reflection would get wrong with this update. */
internal fun Annotations.problems(
    installed: Map<String, String>,
    isNew: (IrClass) -> Boolean,
): List<String> = buildList {
    for ((key, now) in all) {
        if (key.startsWith(Annotations.DEFAULTS)) {
            // Nobody can have used one that is new, and a use of it is new as well.
            if (key in installed && installed[key] != now.hash)
                add(defaultsMessage(now.declaration))
            continue
        }
        val home = now.declaration.let { it as? IrClass ?: it.parentClassOrNull }
        if (installed[key] != now.hash || home != null && isNew(home))
            add(annotationMessage(now.declaration))
    }
    for (key in installed.keys) if (key !in all) {
        val what = key.removePrefix(Annotations.DEFAULTS)
        val home = declared["class " + classOf(what)] as? IrClass
        when {
            key != what -> declared[what]?.let { add(defaultsMessage(it)) }
            what in declared -> add("$what lost its annotations. $ADVICE")
            // Whoever looks for them still finds the function in the class of the installed app.
            home != null && !home.isInterface && !isNew(home) -> add("$what is gone. $ADVICE")
        }
    }
}

/** `shop.Cart` for `fun shop.Cart.add(kotlin.Int):kotlin.Unit` */
private fun classOf(key: String) =
    key.substringAfter(' ').substringBefore('(').substringBefore(':').substringBeforeLast('.', "")

private fun defaultsMessage(d: IrDeclaration) =
    "${loc(d)}: the default values of @${(d as IrClass).name} have changed. $ADVICE"

internal fun annotationMessage(d: IrDeclaration): String {
    val name = (d as? IrDeclarationWithName)?.name ?: "it"
    return "${loc(d)}: $name is new or changed and has annotations that the app can read while it runs, such as ${nameOfFirst(d)}. $ADVICE"
}

/** For a member of an object that the update makes, see [Annotations.of]. */
internal fun objectMessage(d: IrDeclaration): String {
    val name = (d as? IrDeclarationWithName)?.name ?: "it"
    return "${loc(d)}: $name has annotations that the app can read while it runs, such as ${nameOfFirst(d)}. It is in an object that the update would make, and those have none. $OR_STORE"
}

private fun nameOfFirst(d: IrDeclaration): String {
    val all = Annotations.partsOf(d).flatMap { it.annotations }
    return "@" + (all.firstOrNull()?.symbol?.owner?.parentAsClass?.name ?: "?")
}

private const val OR_STORE =
    "If nobody reads them, give the annotation class `@Retention(AnnotationRetention.BINARY)`, otherwise ship a new store build"
private const val ADVICE = "Reflection would still see those of the installed app. $OR_STORE"
