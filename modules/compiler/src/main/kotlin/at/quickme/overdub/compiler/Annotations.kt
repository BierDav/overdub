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
import org.jetbrains.kotlin.ir.symbols.IrTypeParameterSymbol
import org.jetbrains.kotlin.ir.types.*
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

    /**
     * What reflection and Java serialization see of a declaration, and its code and its name do not
     * say. Gson, Retrofit and the like go by it. It is in the manifest as it is, so that a later
     * version of Overdub can look at more of it without a new store build.
     *
     * @param flags the annotations for the JVM, such as `JvmField` and `Transient`
     * @param type of a property or a result with its type arguments, what a class extends, or the
     *   annotations of a file
     * @param more the modifiers, type parameters and parameters. Nothing compares them yet
     */
    data class Seen(val flags: Set<String>, val type: String, val more: String) {
        fun line(key: String) = "g\t${flags.joinToString(" ")}\t$type\t$key\t$more"

        companion object {
            /** The columns of a [line]. */
            fun of(p: List<String>) =
                Seen(p[1].split(' ').filterTo(LinkedHashSet()) { it != "" }, p[2], p[4])
        }
    }

    val seen = LinkedHashMap<String, Seen>()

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
                        seen[key] = seenOf(declaration)
                        val text = visible(declaration)
                        if (text != "") all[key] = Annotated(declaration, sha(text))
                        val values = (declaration as? IrClass)?.let(::defaults).orEmpty()
                        if (values != "") all[DEFAULTS + key] = Annotated(declaration, sha(values))
                    }
                    super.visitDeclaration(declaration)
                }
            }
        for (f in files) {
            f.acceptChildrenVoid(visitor)
            // the class of the file has its functions and properties
            if (f.declarations.any { it !is IrClass })
                seen[FILE + f.packageFqName.asString() + "/" + Keys.file(f)] = seenOf(f)
        }
    }

    private fun seenOf(f: IrFile) =
        Seen(
            emptySet(),
            f.annotations.filter { it.isVisible() }.joinToString(" ", transform = ::oneLine),
            // such as `@file:JvmName`
            f.annotations.filter { it.isForJvm() }.joinToString(" ", transform = ::oneLine),
        )

    private fun seenOf(d: IrDeclaration): Seen {
        val field = (d as? IrProperty)?.backingField
        val type =
            when (d) {
                is IrClass -> d.superTypes.joinToString("&", transform = ::full)
                is IrFunction -> full(d.returnType)
                is IrProperty -> (field?.type ?: d.getter?.returnType)?.let(::full).orEmpty()
                else -> ""
            }
        val parameters = (d as? IrTypeParametersContainer)?.typeParameters.orEmpty()
        val more =
            listOfNotNull(
                (d as? IrDeclarationWithVisibility)?.visibility?.name,
                (d as? IrOverridableMember)?.modality ?: (d as? IrClass)?.modality,
                "var".takeIf { d is IrProperty && d.isVar },
                "lateinit".takeIf { d is IrProperty && d.isLateinit },
                "const".takeIf { d is IrProperty && d.isConst },
                "field".takeIf { field != null },
                "value".takeIf { d is IrClass && d.isValue },
                "fun".takeIf { d is IrClass && d.isFun },
                "suspend".takeIf { d is IrFunction && d.isSuspend },
                "infix".takeIf { d is IrSimpleFunction && d.isInfix },
                "operator".takeIf { d is IrSimpleFunction && d.isOperator },
                "inline".takeIf { d is IrFunction && d.isInline },
            ) +
                parameters.map { p ->
                    val own =
                        p.annotations
                            .filter { it.isVisible() }
                            .joinToString("", transform = ::oneLine)
                    "<$own${p.variance.label} ${p.name}:${p.superTypes.joinToString("&", transform = ::full)}>"
                } +
                (d as? IrFunction)?.parameters.orEmpty().map { p ->
                    "(${if (p.varargElementType != null) "vararg " else ""}${p.name}:${full(p.type)}${if (p.defaultValue != null) "=" else ""})"
                } +
                // such as the classes of `@Throws`
                d.annotations.filter { it.isForJvm() && it.arguments.isNotEmpty() }.map(::oneLine)
        return Seen(flags(d), type, more.joinToString(" "))
    }

    private fun keyOf(d: IrDeclaration): String? =
        when (d) {
            is IrClass -> "class " + Keys.cls(d).removeSuffix("'")
            is IrFunction -> if (d.isFakeOverride || d.isInsideCode()) null else "fun " + Keys.fn(d)
            is IrProperty -> if (d.isFakeOverride) null else "val " + Keys.prop(d)
            is IrEnumEntry -> "entry " + Keys.cls(d.parentAsClass).removeSuffix("'") + "." + d.name
            else -> null
        }

    /** `annotation class Get(val path: String = "/")`: each `@Get` without a path has this one. */
    private fun defaults(c: IrClass): String =
        if (c.kind != ClassKind.ANNOTATION_CLASS || !c.isVisible()) ""
        else
            c.primaryConstructor?.parameters.orEmpty().joinToString("") { p ->
                p.defaultValue?.let { "${p.name}=${it.expression.dump()}" }.orEmpty()
            }

    companion object {
        /**
         * What reflection sees of [c], a class inside of code, and its code does not say. Such a
         * class has no line of its own in the manifest: this belongs to the function around it.
         *
         * @param real puts in the types that an inline function has here
         */
        fun inside(c: IrClass, real: (IrType) -> IrType): String {
            fun text(types: List<IrType>) = types.joinToString(";") { full(real(it)) }
            val members =
                c.declarations
                    .filterNot { it.isFakeOverride }
                    .flatMap { d ->
                        if (d is IrProperty) listOfNotNull(d, d.getter, d.setter) else listOf(d)
                    }
            return (listOf(c) + members).joinToString("") { d ->
                val types =
                    when (d) {
                        is IrClass -> if (d === c) text(d.superTypes) else ""
                        is IrProperty -> text(listOfNotNull(d.backingField?.type))
                        is IrField -> text(listOf(d.type))
                        is IrFunction -> text(d.parameters.map { it.type } + d.returnType)
                        else -> ""
                    }
                val all = flags(d).joinToString(" ") + types + visible(d)
                if (all == "") "" else "${(d as? IrDeclarationWithName)?.name} $all\n"
            }
        }

        private fun flags(d: IrDeclaration): Set<String> =
            listOfNotNull(d, (d as? IrProperty)?.backingField)
                .flatMap { it.annotations }
                .filter { it.isForJvm() }
                .mapTo(sortedSetOf()) { it.symbol.owner.parentAsClass.name.asString() }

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

        private fun text(x: IrAnnotationContainer) =
            x.annotations
                .filter { it.isVisible() }
                .map { it.symbol.owner.parentAsClass.kotlinFqName.asString() to it.dump() }
                // the order only counts for several of one class
                .sortedBy { (name, _) -> name }
                .joinToString("") { (_, all) -> all }

        /** With everything that the signature for Java depends on. */
        private fun full(t: IrType): String {
            if (t !is IrSimpleType) return "dyn"
            val jvm =
                t.annotations
                    .filter { it.isForJvm() || it.isVisible() }
                    .joinToString("") { oneLine(it) + " " }
            val arguments =
                t.arguments.map { a ->
                    if (a is IrTypeProjection) a.variance.label + " " + full(a.type) else "*"
                }
            // a class that the update replaces has a mark in its name
            val name =
                (t.classifier as? IrTypeParameterSymbol)
                    ?.owner
                    ?.name
                    ?.asString()
                    ?.plus(if (t.isMarkedNullable()) "?" else "") ?: Keys.ty(t).replace("'", "")
            return jvm +
                name +
                if (arguments.isEmpty()) "" else arguments.joinToString(",", "<", ">")
        }

        /**
         * What has an annotation in [c], a class inside of code. Reflection still finds those of
         * members that it only inherits.
         */
        fun of(c: IrClass): IrDeclaration? =
            (listOf(c) + c.declarations.filterNot { it.isFakeOverride }).find(::isRead)

        fun isRead(d: IrDeclaration) = partsOf(d).any { x -> x.annotations.any { it.isVisible() } }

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

        /** With the full names of all classes, and the same for nothing else. */
        private fun oneLine(x: IrConstructorCall) =
            x.dump().trim().replace("\\", "\\\\").replace("\n", "\\n").replace("\t", "\\t")

        /** `@JvmField`, `@Transient`, `@JvmSuppressWildcards` and the like. */
        private fun IrConstructorCall.isForJvm() =
            symbol.owner.parentAsClass.packageFqName?.asString() == "kotlin.jvm"

        /** One of the [Seen.flags]. */
        const val TRANSIENT = "Transient"

        /** In front of the key of a file in [seen]. */
        const val FILE = "file "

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

/**
 * Where reflection goes on with what the installed app says about a type or a modifier.
 *
 * @param installed see [Annotations.seen]. What is missing there is new, or an older version of
 *   Overdub has made the store build
 * @return refusals, and notes where hardly anybody looks
 */
internal fun Annotations.changesSeen(
    installed: Map<String, Annotations.Seen>,
    isNew: (IrClass) -> Boolean,
): Pair<List<String>, List<String>> {
    val errors = ArrayList<String>()
    val notes = ArrayList<String>()
    for ((key, now) in seen) {
        val old = installed[key] ?: continue
        if (key.startsWith(Annotations.FILE)) {
            if (old.type != now.type)
                errors.add(
                    "${key.substringAfterLast('/')}:1: the annotations of this file are new or " +
                        "changed. $ADVICE"
                )
            continue
        }
        val d = declared.getValue(key)
        if (d !is IrProperty && d !is IrSimpleFunction) continue
        if (d.parentClassOrNull?.let(isNew) == true) continue
        val name = "${loc(d)}: ${(d as IrDeclarationWithName).name}"
        val flag =
            ((old.flags - now.flags) + (now.flags - old.flags)).firstOrNull { it in LOOKED_AT }
        when {
            flag == Annotations.TRANSIENT ->
                errors.add(
                    "$name got or lost @Transient, and serialization would still go by the " +
                        "installed app. Undo that or ship a new store build"
                )
            old.type != now.type && Annotations.isRead(d) ->
                errors.add(
                    "$name had the type ${old.type}. Libraries such as Retrofit or Gson that " +
                        "read its annotations would still see that one. Undo that or ship a new " +
                        "store build"
                )
            old.type != now.type && d is IrProperty && d.parentClassOrNull?.isData == true ->
                notes.add("$name had the type ${old.type}. Reflection, as in Gson, still sees that")
            flag != null ->
                notes.add("$name got or lost @$flag. Reflection still sees the installed app")
        }
    }
    return errors to notes
}

private val LOOKED_AT = listOf(Annotations.TRANSIENT, "JvmField", "JvmStatic", "JvmOverloads")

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
