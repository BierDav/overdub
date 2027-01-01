@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler

import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.delegation
import at.quickme.overdub.compiler.codegen.instanceFields
import at.quickme.overdub.compiler.codegen.isExtendable
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.outerFile
import at.quickme.overdub.compiler.codegen.sha
import at.quickme.overdub.compiler.parts.callsOf
import org.jetbrains.kotlin.descriptors.ClassKind
import org.jetbrains.kotlin.descriptors.DescriptorVisibilities
import org.jetbrains.kotlin.ir.IrElement
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.IrBody
import org.jetbrains.kotlin.ir.expressions.IrConst
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.name.NameUtils

internal val JVM_NAME = FqName("kotlin.jvm.JvmName")

/** The text in an annotation like `@JvmName("Names")`. */
internal fun IrAnnotationContainer.textIn(annotation: FqName): String? =
    (getAnnotation(annotation)?.arguments?.firstOrNull() as? IrConst)?.value as? String

/** The JVM keeps everything outside of classes in a class for each file. */
internal fun fileClassOf(f: IrFile): String {
    val name =
        f.textIn(JVM_NAME)
            ?: (NameUtils.getPackagePartClassNamePrefix(f.name.substringBeforeLast('.')) + "Kt")
    return f.packageFqName.child(Name.identifier(name)).asString()
}

/**
 * All that the store build writes down about the content of a module. An update makes the same from
 * the new source.
 *
 * This is the only place that says whether a module is another one than in the installed app, and
 * which of its classes and files are. Each of them has a hash of every line about it, so a new kind
 * of line counts without anybody thinking of it.
 *
 * @param items the functions and start values with their hashes
 */
internal class ModuleState(
    private val ext: OverdubExtension,
    m: IrModuleFragment,
    host: IrClass,
    classes: List<IrClass>,
    items: List<Item>,
    resources: Map<String, Res>,
    files: ComposeFiles,
    private val jvm: Boolean,
) {
    /** For the manifest. The functions are not in it: they also have a number there. */
    val lines = ArrayList<String>()

    val compatibleShapes = HashMap<String, String>()

    private val about = LinkedHashMap<String, ArrayList<String>>()

    private fun add(what: String, line: String) {
        lines.add(line)
        about.getOrPut(what) { ArrayList() }.add(line)
    }

    /**
     * By `class <name>`, `file class <name>` and `resource <name>`. Native code has no file
     * classes, and there the names are `function <name>`, `property <name>` and `file <name>` for
     * what is private.
     */
    val hashes: Map<String, String>
        get() = about.mapValues { (_, all) -> sha(all.sorted().joinToString("\n")) }

    init {
        val own = classes.filter { !it.isInsideCode() && it !== host && !ext.skipFile(it.file) }
        for (c in own) {
            if (ext.o["universal"] != null && ext.o["mode"] == "host" && ext.independentFields(c)) {
                // Both the class and its synthesized field assignments record declaration order.
                // The shape includes each constructor body and all literal values.
                val shape = ext.shape(c, byName = true)
                compatibleShapes[Keys.cls(c)] = shape
                for (ctor in c.constructors) compatibleShapes["ctor:" + Keys.fn(ctor)] = shape
            }
            add(nameOf(c), "C\t${ext.shape(c)}\t${Keys.cls(c)}")
            for ((f, sig) in ext.members(c)) {
                val o = f.allOverridden().filter { !it.isFakeOverride }.map { Keys.fn(it) }
                add(
                    nameOf(c),
                    (listOf("E", Keys.cls(c), sig, Keys.fn(f)) + o).joinToString("\t"),
                )
            }
        }
        own.filter { it.isExtendable() }.forEach(::layout)
        // Generated files hold 100 accessors each, so one less moves others to another file. What
        // is in an accessor is in the line about its resource.
        val accessors = resources.values.mapTo(HashSet()) { it.p }
        for (p in ext.statProps(classes, m)) if (p.backingField != null) {
            val line = "P\t${ext.staticSig(p)}\t${Keys.prop(p)}"
            // whether Compose can compare objects of a class; the installed app keeps its answer
            if (p in accessors || p.name.asString().endsWith("\$stableprop")) lines.add(line)
            else add(home(p), line)
        }
        order(m, own)
        for ((k, v) in resources) add("resource $k", "R\t${v.content}\t$k\t${v.code}")
        for ((k, v) in files.hashes) add("resource $k", "U\t$v\t$k")
        for (i in items) {
            // The shape of the class contains its constructors.
            if (i.kind == "ctor" || property(i.owner) in accessors) continue
            about
                .getOrPut(home(i.owner)) { ArrayList() }
                .add("${i.hash} ${i.g?.sync == true} ${i.key}")
        }
        forCompiledCode(m, host)
        if (jvm && !ext.clr) {
            val annotations = Annotations(m.sources().filterNot(ext::skipFile), host)
            for ((key, x) in annotations.all) lines.add("b\t${x.hash}\t$key")
            for ((key, x) in annotations.seen) lines.add(x.line(key))
        }
    }

    /**
     * What the code of a function does not say, but compiled code of others relies on. It can leave
     * out an argument, so the default value belongs to it. And it calls the function by a name that
     * `@JvmName` can give to another one.
     */
    private fun forCompiledCode(m: IrModuleFragment, host: IrClass) {
        val all =
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                override fun visitBody(body: IrBody) = Unit

                override fun visitClass(declaration: IrClass) {
                    if (declaration !== host) super.visitClass(declaration)
                }

                override fun visitFunction(declaration: IrFunction) {
                    for ((i, p) in declaration.parameters.withIndex()) p.defaultValue?.let {
                        about
                            .getOrPut(home(declaration)) { ArrayList() }
                            .add("${Keys.fn(declaration)}#$i ${sha(ext.txt!!.text(it.expression))}")
                    }
                    if (!jvm || declaration.isFakeOverride) return
                    val calls = callsOf(declaration, jvm)
                    if (calls.size > 1 || declaration.textIn(JVM_NAME) != null)
                        about
                            .getOrPut(home(declaration)) { ArrayList() }
                            .add("${Keys.fn(declaration)} is ${calls.joinToString()}")
                }
            }
        for (f in m.sources()) if (!ext.skipFile(f)) f.acceptChildrenVoid(all)
    }

    private fun layout(c: IrClass) {
        add(nameOf(c), "G\t${ext.base(c)}\t${Keys.cls(c)}")
        for (f in c.instanceFields()) add(
            nameOf(c),
            "J\t${ext.fieldSig(f)}\t${ext.fieldKey(f)}",
        )
        for (k in c.constructors) if (k.delegation() != null)
            add(nameOf(c), "K\t${ext.delegationSig(k)}\t${Keys.fn(k)}")
    }

    /** What runs when a file or an object starts. */
    private fun order(m: IrModuleFragment, own: List<IrClass>) {
        val text = ext.txt!!
        for (f in m.sources()) if (!ext.skipFile(f)) {
            val line = text.line(text.seq(f.declarations))
            // nothing runs, as in a file that has only functions
            if (line == "") lines.add("O\t${Keys.touch(f)}\t")
            else add(nameOf(f), "O\t${Keys.touch(f)}\t$line")
        }
        for (c in own) if (c.kind == ClassKind.OBJECT)
            add(nameOf(c), "O\t${Keys.cls(c)}\t" + text.line(text.seq(c.declarations)))
    }

    private fun property(d: IrDeclaration): IrProperty? {
        var x: IrDeclaration? = d
        while (x != null) {
            val p =
                x as? IrProperty
                    ?: (x as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
                    ?: (x as? IrField)?.correspondingPropertySymbol?.owner
            if (p != null) return p
            x = x.parent as? IrDeclaration
        }
        return null
    }

    private fun home(d: IrDeclaration): String {
        (d.parent as? IrClass)
            ?.takeIf { !it.isInsideCode() }
            ?.let {
                return nameOf(it)
            }
        val x = property(d) ?: d
        val isAlone = (x as? IrDeclarationWithVisibility)?.isForWholeApp() == true
        return when {
            jvm || !isAlone -> nameOf(d.outerFile()!!)
            x is IrProperty -> "property ${Keys.prop(x)}"
            else -> "function ${Keys.fn(x as IrFunction)}"
        }
    }

    /** Whether Kotlin/Native takes it for the same one as in another module. */
    private fun IrDeclarationWithVisibility.isForWholeApp() =
        parent is IrFile &&
            visibility != DescriptorVisibilities.PRIVATE &&
            !(this is IrSimpleFunction && name.asString() == "main")

    private fun nameOf(c: IrClass) = CLASS + c.kotlinFqName.asString()

    fun nameOf(f: IrFile): String =
        if (jvm) FILE_CLASS + fileClassOf(f) else "file ${Keys.touch(f).substringAfter(':')}"

    internal companion object {
        private const val CLASS = "class "
        private const val FILE_CLASS = "file class "

        /**
         * What a [name] of [hashes] is in the app. For the JVM a file with functions is a class
         * like every other, so `Utils.kt` and `object UtilsKt` are two things with one name.
         */
        fun inApp(name: String) = name.replace(FILE_CLASS, CLASS)

        /** The full name of the class that a [name] of [hashes] stands for, if it is one. */
        fun classIn(name: String): String? =
            inApp(name).takeIf { it.startsWith(CLASS) }?.removePrefix(CLASS)

        /** Whether an app can only have one with this name of [hashes], also of two modules. */
        fun isForWholeApp(name: String) =
            listOf(CLASS, FILE_CLASS, "function ", "property ").any(name::startsWith)
    }
}
