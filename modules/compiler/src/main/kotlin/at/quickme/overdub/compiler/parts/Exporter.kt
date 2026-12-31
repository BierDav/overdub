@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.parts

import at.quickme.overdub.compiler.OverdubExtension
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Unsupported
import at.quickme.overdub.compiler.codegen.ctorFn
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.patch.Hash
import at.quickme.overdub.compiler.patch.Safety
import at.quickme.overdub.compiler.sources
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.FqName

private val PUBLISHED = FqName("kotlin.PublishedApi")
private val UNUSED = OtherEffect(null, false, emptySet())

/** Whether code of other modules can use this, also inside of an inline function. */
internal fun IrDeclaration.isForOthers(): Boolean {
    var d: IrDeclaration = this
    while (true) {
        val v = (d as? IrDeclarationWithVisibility)?.visibility
        val isPublic =
            v == null ||
                v == DescriptorVisibilities.PUBLIC ||
                v == DescriptorVisibilities.PROTECTED ||
                d.isPublished()
        if (!isPublic) return false
        if (d.parent is IrFunction) return false
        d = d.parent as? IrDeclaration ?: return true
    }
}

private fun IrDeclaration.isForJava(): Boolean {
    val v = (this as? IrDeclarationWithVisibility)?.visibility
    // A private class of a file is one of the package for Java.
    val isOfPackage = this is IrClass && parent is IrFile
    if (v == DescriptorVisibilities.PRIVATE && !isOfPackage || parent is IrFunction) return false
    return (parent as? IrDeclaration)?.isForJava() != false
}

/**
 * What Java code can use and other Kotlin code cannot: Java does not know `internal`. An update
 * cannot change Java code, and that contains the values of constants, for example.
 *
 * For the module that starts the app this is everything, but only if it has Java code: nobody else
 * asks for it. In every other module it is what [Exporter] leaves out. That module cannot know who
 * uses it, so it always writes this down.
 */
internal fun OverdubExtension.forJava(
    g: Gen,
    hash: Hash,
    safety: Safety,
    m: IrModuleFragment,
    host: IrClass,
    direct: ((IrFunction) -> Boolean)? = null,
): Exports? {
    if (!g.jvm || others.name == "" && contents().none(::isJava)) return null
    val exports = Exports(others.name, host.kotlinFqName.asString())
    Exporter(this, g, hash, safety, exports, direct, forJava = true).addAll(m, host)
    return exports
}

/** @param line one of `OverdubExtension.contents` */
internal fun isJava(line: String) = line.startsWith("file '") && ".java'" in line

private fun IrDeclaration.isPublished() =
    hasAnnotation(PUBLISHED) ||
        (this as? IrSimpleFunction)?.correspondingPropertySymbol?.owner?.hasAnnotation(PUBLISHED) ==
            true

/** Names of all classes and interfaces above [c], and its own. */
internal fun superNames(c: IrClass): Set<String> {
    val r = LinkedHashSet<String>()
    fun go(x: IrClass) {
        if (r.add(x.kotlinFqName.asString()))
            for (t in x.superTypes) t.classOrNull?.owner?.let(::go)
    }
    go(c)
    return r
}

/**
 * Collects what other modules have to know about this one, see [Exports].
 *
 * @param direct null for a store build. For an update, the functions that others may have to call
 *   without the installed app in between.
 * @param forJava what only Java code can use instead, see [OverdubExtension.forJava]
 */
internal class Exporter(
    private val ext: OverdubExtension,
    private val g: Gen,
    private val hash: Hash,
    private val safety: Safety,
    private val exports: Exports,
    private val direct: ((IrFunction) -> Boolean)?,
    private val forJava: Boolean = false,
) {
    /** What others can refer to. */
    val names = LinkedHashMap<String, Any>()

    fun add(d: IrDeclaration) {
        if (!(if (forJava) d.isForJava() else d.isForOthers())) return
        if (forJava && ext.others.name != "" && d.isForOthers()) {
            // The others know it already, but perhaps not everything in it.
            when (d) {
                is IrClass -> d.declarations.forEach(::add)
                is IrProperty -> listOfNotNull(d.getter, d.setter).forEach(::add)
                else -> {}
            }
            return
        }
        when (d) {
            is IrFunction -> function(d)
            is IrProperty -> listOfNotNull(d.getter, d.setter).forEach(::add)
            is IrClass -> cls(d)
            is IrEnumEntry -> {}
            else -> {}
        }
    }

    private fun cls(c: IrClass) {
        if (c.isExpect || c.kind == ClassKind.ANNOTATION_CLASS) return
        val replaced = g.isInterp(c)
        val key = Keys.cls(c)
        val code = if (replaced) g.cls(c, emptyMap()).also { g.drain() } else null
        exports.classes[key] = OtherClass(replaced, code?.nf ?: 0, code?.flags ?: 0, superNames(c))
        if (c.kind == ClassKind.OBJECT)
            exports.functions[Others.OBJECT + c.kotlinFqName.asString()] =
                OtherFunction("", "", null, safety.effectOfObject(c))
        if (code != null && direct != null) {
            names["cls:$key"] = code
            if (c.kind == ClassKind.OBJECT) names["obj:$key"] = g.objStatic(c)
            if (c.kind == ClassKind.ENUM_CLASS) names["enum:$key"] = g.enumStatic(c)
        }
        c.declarations.forEach(::add)
    }

    private fun function(f: IrFunction) {
        if (f.isExpect) return
        val code = (f as? IrSimpleFunction)?.real() ?: f
        if (g.isApp(code) || g.isOther(code)) calls(f, Keys.fn(code))
        if (f.isFakeOverride) return
        val key = Keys.fn(f)
        val onlyInUpdate = direct != null && ext.isOnlyInUpdate(g, f)
        var content = ""
        var bad: String? = null
        val hasCode = f.body.let { it != null && it !is IrSyntheticBody }
        if (f is IrConstructor) {
            if (onlyInUpdate)
                constructor(f, key).let { (c, b) ->
                    content = c
                    bad = b
                }
        } else if (hasCode && (f.isInline || onlyInUpdate || direct?.invoke(f) == true)) {
            val (c, b) = code("fn:$key", f) { g.function(f) }
            if (f.isInline) content = c
            bad = b
            if (f.parameters.indices.any { g.inlinesLambda(f, it) }) {
                val name = "susp:$key"
                val why = code(name, f) { g.suspending(f) }.second
                exports.functions[name] = OtherFunction("", c, why, UNUSED)
            }
        }
        exports.functions[key] =
            OtherFunction(
                if (onlyInUpdate) Gen.PATCH_ONLY else ext.constKey(f),
                content,
                bad,
                safety.effectForOthers(f),
            )
        // Java can only leave out an argument with a function that Kotlin has made for it
        if (forJava && !f.hasOverloads()) return
        for ((i, p) in f.parameters.withIndex()) p.defaultValue?.expression?.let { e ->
            val (c, b) = code("default:$key#$i", e) { g.defaultFn(f, i) }
            exports.defaults["$key#$i"] =
                OtherFunction("", c, b, safety.effectForOthers(e, f.parameters))
        }
    }

    private fun calls(f: IrFunction, code: String) {
        val all = callsOf(f, g.jvm)
        exports.calls[all.first()] = code
        // Kotlin does not make a function that the source has itself.
        for (c in all.drop(1)) exports.calls.putIfAbsent(c, code)
    }

    private fun constructor(f: IrConstructor, key: String): Pair<String, String?> {
        val c = f.parentAsClass
        val both = ArrayList<Pair<String, String?>>()
        if (g.isInterp(c)) both += code("ctor:$key", f) { g.ctorFn(f, emptyMap(), c) }
        if (c.modality != Modality.ABSTRACT && c.modality != Modality.SEALED)
            both += code("new:$key", f) { g.create(f) }
        return both.joinToString("") { it.first } to both.firstNotNullOfOrNull { it.second }
    }

    /** Hash of the code and why it cannot be translated, if so. */
    private fun code(name: String, e: IrElement, make: () -> GFn): Pair<String, String?> {
        val f =
            try {
                make().also { g.drain() }
            } catch (x: Unsupported) {
                GFn(name, emptyList(), 0, false).also { it.bad = x.message ?: "unsupported" }
            }
        if (direct != null) names[name] = f
        val bad = safety.bad(f)
        return (if (bad == null) hash.of(f) else "X" + sha(safety.text(e))) to bad
    }

    /** Everything outside of code in [m] except for what Overdub has generated. */
    fun addAll(m: IrModuleFragment, host: IrClass) {
        for (f in m.sources()) if (!ext.skipFile(f))
            for (d in f.declarations) if (d !== host && !(d is IrClass && d.isInsideCode())) add(d)
    }
}
