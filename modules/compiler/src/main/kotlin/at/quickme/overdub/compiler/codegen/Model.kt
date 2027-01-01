@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.compiler.parts.Others
import at.quickme.overdub.compiler.parts.Part
import java.security.MessageDigest
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.types.Variance

class Unsupported(msg: String) : RuntimeException(msg)

fun no(msg: String): Nothing = throw Unsupported(msg)

/** Value kinds, same numbers as in the runtime. */
fun kindOf(t: IrType): Int =
    when {
        t !is IrSimpleType || t.classifier !is IrClassSymbol -> 0
        t.isBoolean() -> 1
        t.isByte() -> 2
        t.isShort() -> 3
        t.isChar() -> 4
        t.isInt() -> 5
        t.isLong() -> 6
        t.isFloat() -> 7
        t.isDouble() -> 8
        else -> 0
    }

/** Composable or with a composable block as parameter, seen after the Compose plugin ran. */
fun IrFunction.usesComposables() = parameters.any {
    it.name.asString() == "\$composer" ||
        it.type.hasAnnotation(COMPOSABLE) ||
        it.type.classOrNull?.owner?.name?.asString()?.startsWith("ComposableFunction") == true
}

private val COMPOSABLE = FqName("androidx.compose.runtime.Composable")

/**
 * A function of the app that code calls by its name: the linker decides whether the call goes
 * through the installed app.
 *
 * @param key its name, see [Keys.fn]. For another module it contains the module.
 * @param other whether it belongs to another module than the code
 * @param inline native callers contain a copy of its code, so there is nothing to call in the app
 * @param overridable only the app finds the right version for an object
 */
class Callee(
    val key: String,
    val other: Boolean,
    val inline: Boolean,
    val overridable: Boolean,
) {
    /** What an update has for it if it is not for [other] modules, which only know [key]. */
    var code: GFn? = null
}

/**
 * Something that another module of the app contributes to the update.
 *
 * @param name what it is and its key, such as `fn:sample/'core'/price():kotlin.Int`
 * @param member for the call of a new overridable member: its name inside of a class
 */
class Ext(val name: String, val member: String = "")

/**
 * A reference inside code that the linker resolves. N=native thunk, F=app function (patched or
 * native, an [IrFunction] of this module or a [Callee]), I=own function, S=string, L=long, C=class,
 * V=static, K=method key.
 */
class Fix(val pos: Int, val kind: Char, val v: Any, val opPos: Int = -1) {
    /** What it is in every app, if that is not [v] because this one lacks it. */
    var means: String? = null

    /** For a [Native] that belongs to a bridge class: the [GCls.bridgeOwner]. */
    var owner: String? = null
}

class GFn(val name: String, val pk: List<Int>, val ret: Int, val suspend: Boolean) {
    var code = IntArray(64)
    var n = 0
    val fixes = ArrayList<Fix>()
    val handlers = ArrayList<IntArray>()
    var nregs = 0
    var id = -1
    var capsList: List<Any> = emptyList()
    var bad: String? = null

    /**
     * Why the installed app cannot run it, although another one could. Unlike [bad], this is not in
     * the fingerprint: a function without a change stays one, and nobody asks.
     */
    var lacks: String? = null

    /** Set for a function of another module; the linker puts that one here. */
    var ext: Ext? = null

    /** The module whose code this is. Null for the module that is being compiled. */
    internal var part: Part? = null

    /**
     * Inline functions of other modules that the installed app has compiled into the native code
     * behind this function: name and content.
     */
    val copied = LinkedHashMap<String, String>()

    /**
     * Types that the code only has without their details, as in `x as? Array<String>`. Native code
     * looks at them, so another one is another function.
     */
    val types = ArrayList<String>()

    /**
     * Code that depends on what the installed app has, by its first position: the end, and what it
     * means in every app. It has the same length everywhere and only sets one register, which is
     * its second word.
     */
    val same = HashMap<Int, Pair<Int, String>>()

    /** JVM: runs while holding the monitor of its first argument (`@Synchronized`). */
    var sync = false

    /** Positions in [code] of keys of Compose groups, and what the linker writes there instead. */
    val groupKeys = HashMap<Int, Int>()

    /** Positions in [code] of [ComposableCall.flags], and the names of the calls. */
    val callFlags = HashMap<Int, Int>()

    /** The source file and the first line of the function, null and 0 if nobody wrote it. */
    var file: String? = null
    var firstLine = 0

    /** Positions in [code], each with the line from there on, counted from [firstLine]. */
    val lines = ArrayList<IntArray>()

    /** The line that the next instruction comes from. */
    var line = 0

    fun add(x: Int) {
        if (line != (lines.lastOrNull()?.get(1) ?: 0)) {
            if (lines.lastOrNull()?.get(0) == n) lines.removeLast()
            if (line != (lines.lastOrNull()?.get(1) ?: 0)) lines += intArrayOf(n, line)
        }
        if (n == code.size) code = code.copyOf(n * 2)
        code[n++] = x
    }
}

class GCls(val name: String, val ir: IrClass?) {
    var sup: GCls? = null

    /** The numbers of its own `@Volatile` fields, which have a cell of the runtime in them. */
    val cells = ArrayList<Int>()
    val ifaces = ArrayList<GCls>()
    var nf = 0
    var flags = 0
    val fieldIdx = HashMap<Any, Int>()
    val caps = ArrayList<Any>()
    val methods = LinkedHashMap<String, GFn>()
    val bridge = LinkedHashMap<String, GFn>()
    var id = -1
    var nativeBridge: String? = null

    /** What [nativeBridge] would be if the app had all of them. For an enum with an interface. */
    var bridgeInNewApp: String? = null
    var nativeRootArgs = false

    /**
     * Says which code works with the bridge class of the same objects. Several modules can have one
     * with this name, each with other constructors, so the constructors and all that needs an
     * object of it have to come from the same module. Subclasses go through the constructor of the
     * class directly below the native one. Below an interface they can have another bridge class,
     * and the super calls of the classes above have to work with that as well.
     */
    val bridgeOwner: String
        get() {
            var c = this
            while (c.sup?.nativeBridge != null) c = c.sup!!
            // all anonymous objects of a function have the same name
            val place = c.ir?.takeIf { it.isInsideCode() }?.startOffset
            return listOfNotNull(c.name, place, c.nativeBridge).joinToString("|")
        }

    /** Not an anonymous object or a class inside of a function. */
    var isDeclared = ir?.isInsideCode() == false

    /** For a class inside of code: what reflection sees of it, see `Annotations.inside`. */
    var seen = ""

    /**
     * Set if the app can read annotations of this object while it runs: what to say, because the
     * objects of an update have none. The same goes for the type in a `TypeToken<…>`.
     */
    var annotated: String? = null

    /** The module that supplied this class, or null for the module that starts the app. */
    internal var part: Part? = null

    /** Set for a class of another module; the linker puts that one here. */
    var ext: Ext? = null
}

class GStatic(val key: String) {
    var init: GFn? = null
    var id = -1

    /** Set for a value of another module; the linker puts that one here. */
    var ext: Ext? = null
}

/**
 * Something the interpreter needs from the native side. `make` is kept in Thunks.kt; the key is the
 * contract with the manifest.
 */
/**
 * The file has code that runs at its first use, natively at the first access to a top-level
 * function or property, but not for classes in the file.
 */
fun IrFile.hasInit() = declarations.any {
    it is IrProperty &&
        it.backingField?.initializer.let { i ->
            i != null && i.expression !is org.jetbrains.kotlin.ir.expressions.IrConst
        }
}

/**
 * Its getter is not marked suspend in the IR but reads the continuation, so it needs a suspend
 * dispatcher.
 */
const val COROCTX = "kotlin.coroutines.<get-coroutineContext>"

/** A member of a Java class that Kotlin knows under a kotlin.collections name, such as `size`. */
fun IrSimpleFunction.isJavaCollectionMember() =
    origin == IrDeclarationOrigin.IR_EXTERNAL_JAVA_DECLARATION_STUB &&
        allOverridden().any {
            it.parentAsClass.kotlinFqName.asString().let { n ->
                n.startsWith("kotlin.collections.") || n == "kotlin.CharSequence"
            }
        }

fun IrClass.isJavaClass() = origin == IrDeclarationOrigin.IR_EXTERNAL_JAVA_DECLARATION_STUB

/**
 * Whether objects of an update below this class of the app keep the member [f] of a Java
 * collection. Kotlin 2.5 compiles `super.size` to an endless recursion when a Kotlin class sits
 * between a class and the Java collection, and with type arguments functions have a second version.
 */
fun IrClass.keeps(f: IrSimpleFunction) =
    kind != ClassKind.INTERFACE && f.modality != Modality.ABSTRACT && f.isJavaCollectionMember()

/** Both versions of `toArray` in a Java collection. Kotlin's collections do not have them. */
fun IrSimpleFunction.isToArray() =
    origin == IrDeclarationOrigin.IR_EXTERNAL_JAVA_DECLARATION_STUB &&
        name.asString() == "toArray" &&
        parameters.drop(1).all { it.type.classOrNull?.owner?.name?.asString() == "Array" } &&
        parentAsClass.getAllSuperclasses().any {
            it.kotlinFqName.asString().startsWith("kotlin.collections.")
        }

/** On the JVM these have a `toString` of their own, which Kotlin's `Throwable` does not declare. */
fun IrClass.isThrowable() =
    (getAllSuperclasses() + this).any { it.kotlinFqName.asString() == "kotlin.Throwable" }

/** Protected functions and fields that a class inherits from library classes. */
fun IrClass.protectedLibraryMembers(isApp: (IrClass) -> Boolean): List<IrDeclaration> {
    val r = LinkedHashSet<IrDeclaration>()
    var c: IrClass? = this
    while (c != null) {
        if (!isApp(c))
            for (d in c.declarations) for (x in
                when (d) {
                    is IrProperty -> listOfNotNull(d.getter, d.setter, d.backingField)
                    else -> listOf(d)
                }) if (
                (x is IrSimpleFunction && !x.isFakeOverride && x.modality != Modality.ABSTRACT ||
                    x is IrField && !x.isStatic) &&
                    (x as IrDeclarationWithVisibility).visibility.name.let {
                        it == "protected" || it == "protected_and_package"
                    }
            )
                r.add(x)
        c =
            c.superTypes.firstNotNullOfOrNull { t ->
                t.classOrNull?.owner?.takeIf { it.kind == ClassKind.CLASS }
            }
    }
    return r.toList()
}

class Native(
    val key: String,
    val file: IrFile?,
    val kind: String,
    val target: Any?,
    val mask: Long = 0,
    val targs: List<IrType> = emptyList(),
    val sup: IrClassSymbol? = null,
    val suspend: Boolean = false,
    val extra: Any? = null,
    val owner: String? = null,
) {
    /** How many registers it reads, null if only the entry point knows. */
    val arguments: Int?
        get() =
            when (kind) {
                "call",
                "new" -> (target as? IrFunction)?.parameters?.size?.minus(mask.countOneBits())
                "obj",
                "kcls",
                "zero",
                "touch" -> 0
                else -> null
            }
}

/**
 * A class of the installed app whose fields or constructors are different in the patch. It stays
 * the same class for everyone: its objects are real ones, and only what is new lives in the patch.
 *
 * @param added fields the installed class does not have; every object carries them in one extra
 *   object of the patch
 * @param entered constructors that the installed app has too. After the call of the super
 *   constructor they continue in the patch. The others can only be called by the patch.
 */
class Extended(val c: IrClass, val added: List<IrField>, val entered: Set<IrConstructor>) {
    /** The constructors that only the patch can call. */
    fun onlyInUpdate(): List<IrConstructor> =
        c.constructors.filter { it !in entered && it.delegation() != null }.toList()
}

/** Classes that a patch can extend; objects have their own way, see `Gen.newProps`. */
private val STYLES =
    setOf(
        "androidx.compose.foundation.text.KeyboardActions",
        "androidx.compose.foundation.text.KeyboardOptions",
        "androidx.compose.ui.text.ParagraphStyle",
        "androidx.compose.ui.text.SpanStyle",
        "androidx.compose.ui.text.TextStyle",
    )

/**
 * Whether the properties of an object have the values that a call of this library function omits:
 * the object itself for `copy`, or one that was created without any arguments.
 */
fun IrFunction.hasDefaultsInProperties(): Boolean {
    val c = parentClassOrNull ?: return false
    val n = c.kotlinFqName.asString()
    return if (this is IrConstructor) n in STYLES
    else name.asString() == "copy" && (c.isData || n.startsWith("androidx.compose."))
}

fun IrClass.isExtendable() =
    kind == ClassKind.CLASS && !isValue && !isExpect && !isExternal && !isInsideCode()

fun IrClass.instanceFields(): List<IrField> =
    declarations
        .mapNotNull { d ->
            (d as? IrProperty)?.takeIf { !it.isConst }?.backingField ?: d as? IrField
        }
        .filter { !it.isStatic }

/** The call of the super constructor, or of another constructor of the same class. */
fun IrConstructor.delegation(): org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall? =
    (body as? org.jetbrains.kotlin.ir.expressions.IrBlockBody)?.statements?.firstNotNullOfOrNull {
        it as? org.jetbrains.kotlin.ir.expressions.IrDelegatingConstructorCall
    }

private val VOLATILE = listOf("kotlin.concurrent.Volatile", "kotlin.jvm.Volatile").map(::FqName)

fun IrField.isVolatile(): Boolean = VOLATILE.any { hasAnnotation(it) }

object Keys {
    private val interpreted = ThreadLocal<(IrClass) -> Boolean>()

    /**
     * Which classes exist only in the update; their names end in `'`. The compiler runs a plugin on
     * one thread, and a Kotlin daemon may compile another target on the next one.
     */
    var isInterp: (IrClass) -> Boolean
        get() = checkNotNull(interpreted.get()) { "no generator has been created" }
        set(value) = interpreted.set(value)

    private val modules = ThreadLocal<Others>()

    /** Two modules can have something with the same name, so names have to say which one it is. */
    internal var others: Others
        get() = checkNotNull(modules.get()) { "nobody has looked for the modules" }
        set(value) = modules.set(value)

    /** After a compilation: the thread lives on in the Kotlin daemon, and would keep all of it. */
    fun forget() {
        interpreted.remove()
        modules.remove()
        files.remove()
    }

    /** The name of a module inside of a name, to tell it from a library or a file. */
    fun quoted(module: String) = "'$module'"

    /**
     * What the other modules call something that [module] calls [name] itself: `sample/price()` in
     * the module `core` is `sample/'core'/price()` for them. Classes, their members and libraries
     * have the same name everywhere.
     */
    fun of(module: String, name: String): String {
        val at = if (isOwn(name) && module.isNotEmpty()) name.indexOf('/') + 1 else return name
        return name.substring(0, at) + quoted(module) + "/" + name.substring(at)
    }

    /** The same for a [name] in the module that is being compiled, for use in all modules. */
    fun forAll(name: String): String = of(others.name, name)

    /** Whether [name] means something outside of classes in the module that uses it. */
    fun isOwn(name: String): Boolean {
        val inside = name.substringBefore('(').substringAfter('/', "")
        // private functions have their file in front of them
        return inside != "" && ('/' !in inside || inside.substringBefore('/').endsWith(".kt"))
    }

    /** The module in [name], null if it has none in it. */
    fun moduleOf(name: String): String? =
        name.substringBefore('(').substringAfter("/'", "").substringBefore("'/").ifEmpty { null }

    /** The opposite of [of]: what the module itself calls it. */
    fun inside(name: String): String =
        moduleOf(name)?.let { name.replaceFirst("/" + quoted(it) + "/", "/") } ?: name

    fun cls(c: IrClass): String {
        val b =
            c.kotlinFqName.asString().let {
                if (it.contains("<anonymous>") || it.contains("<no name")) "local:" + it else it
            }
        return if (isInterp(c)) "$b'" else b
    }

    /**
     * Whether [t] is an array of a class that exists only in the update. Native code has `Mode[]`
     * where the interpreter has `Object[]`, so such an array is not the one of the installed app.
     *
     * @param inCode also classes inside of a function: the interpreter makes them, but they do not
     *   count for names, which have to be the same in a store build
     */
    fun isOfUpdate(t: IrType, inCode: Boolean = false): Boolean {
        if (!t.isArray() && !t.isNullableArray()) return false
        fun isMade(e: IrType?): Boolean =
            when (val c = e?.classifierOrNull) {
                is IrClassSymbol ->
                    isInterp(c.owner) && (inCode || !c.owner.isInsideCode()) ||
                        isOfUpdate(e, inCode)
                is IrTypeParameterSymbol -> c.owner.superTypes.any(::isMade)
                else -> false
            }
        return isMade((t as IrSimpleType).arguments.singleOrNull()?.typeOrNull)
    }

    fun ty(t: IrType): String =
        when (t) {
            is IrSimpleType -> {
                val c = t.classifier
                val s =
                    when (c) {
                        is IrClassSymbol -> cls(c.owner) + if (isOfUpdate(t)) "'" else ""
                        is IrTypeParameterSymbol ->
                            // functions can differ in one of several bounds only
                            "T:" +
                                c.owner.superTypes
                                    .joinToString("&") { ty(it).take(80) }
                                    .let { if (it.contains("T:T:T:")) "T" else it }
                        else -> "?"
                    }
                if (t.isMarkedNullable()) "$s?" else s
            }
            else -> "dyn"
        }

    /**
     * The type of the elements of an array. The JVM also knows the elements of an array in there.
     */
    fun element(t: IrType): String {
        val inner = (t as? IrSimpleType)?.arguments?.singleOrNull() as? IrTypeProjection
        if (!t.isArray() || inner == null) return ty(t)
        // an `Array<in String>` can be an `Array<Any>`
        val isIn = inner.variance == Variance.IN_VARIANCE
        return ty(t) + "<${if (isIn) "kotlin.Any" else element(inner.type.makeNotNull())}>"
    }

    fun tyFull(t: IrType): String =
        when (t) {
            is IrSimpleType ->
                ty(t) +
                    (if (t.arguments.isEmpty()) ""
                    else
                        t.arguments.joinToString(",", "<", ">") {
                            (it as? IrTypeProjection)?.let { p -> tyFull(p.type) } ?: "*"
                        })
            else -> "dyn"
        }

    /**
     * The type of a parameter. Functions with the same name may differ only in type arguments, like
     * `average()` of the standard library, or with `@JvmName`. A class that the patch replaces
     * keeps its name in there: a list looks the same with the old and the new objects.
     */
    private fun param(t: IrType): String = ty(t) + tyFull(t).removePrefix(ty(t)).replace("'", "")

    fun parent(d: IrDeclaration): String =
        when (val p = d.parent) {
            is IrClass -> cls(p) + "."
            is IrFile ->
                p.packageFqName.asString() +
                    "/" +
                    // only these may exist twice in a package
                    (if (
                        d is IrDeclarationWithVisibility &&
                            d.visibility == DescriptorVisibilities.PRIVATE ||
                            (d as? IrSimpleFunction)?.name?.asString() == "main"
                    )
                        file(p) + "/"
                    else "")
            is IrPackageFragment -> p.packageFqName.asString() + "/" + others.home(d) + "/"
            is IrFunction -> fn(p) + "/"
            else -> "?/"
        }

    fun fn(f: IrFunction): String =
        parent(f) +
            f.name.asString() +
            f.parameters
                .filter { it.kind != IrParameterKind.DispatchReceiver }
                .joinToString(",", "(", ")") {
                    (if (it.kind == IrParameterKind.ExtensionReceiver) "@" else "") + param(it.type)
                } +
            ":" +
            ty(f.returnType) +
            if (f is IrSimpleFunction && f.isSuspend) "!s" else ""

    /**
     * What an override has in common with the member that it overrides. Nobody can override an
     * internal member of another module, so a member with the same name there is another one.
     */
    fun member(f: IrSimpleFunction): String =
        f.name.asString() +
            (if (f.visibility == DescriptorVisibilities.INTERNAL) "$" + others.moduleOf(f)
            else "") +
            f.parameters
                .filter { it.kind != IrParameterKind.DispatchReceiver }
                .joinToString(",", "(", ")") { ty(it.type) } +
            (if (
                f.isSuspend ||
                    kindOf(f.returnType) == 0 ||
                    f.name.asString() == "equals" ||
                    f.name.asString() == "hashCode"
            )
                ""
            else
                ":" +
                    kindOf(
                        f.returnType
                    )) // an override may return Int where the base returns T: two entries

    /**
     * Two extension properties of one package may have the same name, so the receiver type belongs
     * to the key.
     */
    private fun recv(p: IrProperty?): String =
        p?.getter
            ?.parameters
            ?.firstOrNull { it.kind == IrParameterKind.ExtensionReceiver }
            ?.let { "@" + param(it.type) } ?: ""

    fun prop(p: IrProperty): String = parent(p) + p.name.asString() + recv(p)

    fun touch(f: IrFile): String = "touch:" + f.packageFqName.asString() + "/" + file(f)

    private val files = ThreadLocal.withInitial { HashMap<IrFile, String>() }

    /**
     * The name of [f], such as `Platform.kt`. A package can have several files with this name in
     * different source sets, and all but the first get a number: `Platform#2.kt`.
     */
    fun file(f: IrFile): String =
        files.get().getOrPut(f) {
            val same =
                f.module.files.filter { it.name == f.name && it.packageFqName == f.packageFqName }
            val n = same.sortedBy { it.fileEntry.name }.indexOf(f)
            if (n < 1) f.name
            else f.name.substringBeforeLast('.') + "#${n + 1}." + f.name.substringAfterLast('.')
        }

    fun fld(f: IrField): String = parent(f) + f.name + recv(f.correspondingPropertySymbol?.owner)
}

/** Only the object says which version of the function to call. */
fun IrFunction.isOverridable() =
    this is IrSimpleFunction &&
        parentClassOrNull != null &&
        visibility != DescriptorVisibilities.PRIVATE &&
        !(modality == Modality.FINAL && overriddenSymbols.isEmpty()) &&
        parentAsClass.kind != ClassKind.OBJECT

val IrFunction.isSusp
    get() = this is IrSimpleFunction && isSuspend

/** "File.kt:12" of a declaration, for every message that refuses a patch. */
fun loc(d: IrDeclaration): String {
    val f = d.outerFile() ?: return "?"
    val n = f.fileEntry.name.substringAfterLast('/')
    return if (d.startOffset >= 0) n + ":" + (f.fileEntry.getLineNumber(d.startOffset) + 1) else n
}

fun IrDeclaration.outerFile(): IrFile? {
    var p: IrDeclarationParent? = parent
    while (p != null && p !is IrFile) p = (p as? IrDeclaration)?.parent
    return p as? IrFile
}

/**
 * Declared inside a function, an initializer or an init block. In an init block the parent is the
 * class itself, only the visibility tells.
 */
fun IrDeclaration.isInsideCode(): Boolean {
    var d: IrDeclaration? = this
    while (d != null) {
        if (d is IrDeclarationWithVisibility && d.visibility == DescriptorVisibilities.LOCAL)
            return true
        val p = d.parent
        if (p is IrFunction || p is IrField) return true
        d = p as? IrDeclaration
    }
    return false
}

fun IrFunction.isLocalFn(): Boolean =
    isInsideCode() &&
        (parent !is IrClass ||
            visibility == DescriptorVisibilities.LOCAL &&
                dispatchReceiverParameter == null &&
                this !is IrConstructor)

fun IrSimpleFunction.real(): IrSimpleFunction =
    if (isFakeOverride)
        (resolveFakeOverride() ?: allOverridden().firstOrNull { !it.isFakeOverride } ?: this)
    else this

fun IrSimpleFunction.isDefaultAccessor() = origin == IrDeclarationOrigin.DEFAULT_PROPERTY_ACCESSOR

fun IrSimpleFunction.allOverridden(): List<IrSimpleFunction> {
    val r = LinkedHashSet<IrSimpleFunction>()
    fun go(f: IrSimpleFunction) {
        for (s in f.overriddenSymbols) if (r.add(s.owner)) go(s.owner)
    }
    go(this)
    return r.toList()
}

fun sha(s: String): String = sha(s.toByteArray())

fun sha(content: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(content).take(8).joinToString("") {
        "%02x".format(it)
    }

private val NATIVE_POINTED = FqName("kotlinx.cinterop.NativePointed")

/** C structs, variables and the like, which are only addresses. */
fun IrClass.isNativePointed(): Boolean =
    kotlinFqName == NATIVE_POINTED ||
        superTypes.any { it.classOrNull?.owner?.isNativePointed() == true }

private val INTEROP =
    listOf("ObjCMethod", "ObjCConstructor", "ObjCFactory", "internal.CCall").map {
        FqName("kotlinx.cinterop.$it")
    }

/** A function of a C or Objective-C library. */
fun IrFunction.isInterop(): Boolean = INTEROP.any { hasAnnotation(it) }

/** False for the constructors of an Objective-C class that only create objects of that class. */
fun IrConstructor.isForSubclasses(): Boolean {
    val a = getAnnotation(FqName("kotlinx.cinterop.ObjCConstructor")) ?: return true
    val i = a.symbol.owner.parameters.indexOfFirst { it.name.asString() == "designated" }
    return (a.arguments.getOrNull(i) as? IrConst)?.value != false
}

private val CONVERSIONS =
    listOf("Byte", "Short", "Char", "Int", "Long", "Float", "Double").map { "to$it" }

/** The constant in here, also in a conversion like `0.toByte()`, which the compiler computes. */
private fun IrExpression.converted(): IrConst? =
    when (this) {
        is IrConst -> this
        is IrCall ->
            (arguments.singleOrNull() as? IrConst)?.takeIf {
                symbol.owner.name.asString() in CONVERSIONS && kindOf(it.type) != 0
            }
        else -> null
    }

/** The value and type of a constant, or null. */
fun IrExpression.constant(): String? = converted()?.let { "${it.value} ${Keys.ty(type)}" }

/**
 * Whether a new object has the start value of this field already. Kotlin leaves out such a start
 * value, and what the constructor of the super class wrote into the field stays there. An unsigned
 * 0 only counts for a [native] object, the interpreter stores it as an object.
 */
fun IrField.isEmptyAtFirst(native: Boolean): Boolean {
    val c = initializer?.expression?.converted() ?: return false
    val unsigned = type.isUByte() || type.isUShort() || type.isUInt() || type.isULong()
    if (c.value != null && kindOf(type) == 0 && !(native && unsigned)) return false
    return when (val v = c.value) {
        null,
        false -> true
        is Char -> v.code == 0
        is Float -> v.toRawBits() == 0
        is Double -> v.toRawBits() == 0L
        is Number -> v.toLong() == 0L
        else -> false
    }
}
