@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler

import java.security.MessageDigest
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*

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

/**
 * A reference inside code that the linker resolves. N=native thunk, F=app function (patched or
 * native), I=own function, S=string, L=long, C=class, V=static, K=method key.
 */
class Fix(val pos: Int, val kind: Char, val v: Any, val opPos: Int = -1)

class GFn(val name: String, val pk: List<Int>, val ret: Int, val suspend: Boolean) {
    var code = IntArray(64)
    var n = 0
    val fixes = ArrayList<Fix>()
    val handlers = ArrayList<IntArray>()
    var nregs = 0
    var id = -1
    val deps = LinkedHashSet<String>()
    var capsList: List<Any> = emptyList()
    var bad: String? = null

    fun add(x: Int) {
        if (n == code.size) code = code.copyOf(n * 2)
        code[n++] = x
    }
}

class GCls(val name: String, val ir: IrClass?) {
    var sup: GCls? = null
    val ifaces = ArrayList<GCls>()
    var nf = 0
    var flags = 0
    val fieldIdx = HashMap<Any, Int>()
    val caps = ArrayList<Any>()
    val methods = LinkedHashMap<String, GFn>()
    val bridge = LinkedHashMap<String, GFn>()
    var id = -1
    var done = false
    var nativeBridge: String? = null
    var nativeRootArgs = false
}

class GStatic(val key: String) {
    var init: GFn? = null
    var id = -1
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
)

object Keys {
    lateinit var isInterp: (IrClass) -> Boolean

    fun cls(c: IrClass): String {
        val b =
            c.kotlinFqName.asString().let {
                if (it.contains("<anonymous>") || it.contains("<no name")) "local:" + it else it
            }
        return if (isInterp(c)) "$b'" else b
    }

    fun ty(t: IrType): String =
        when (t) {
            is IrSimpleType -> {
                val c = t.classifier
                val s =
                    when (c) {
                        is IrClassSymbol -> cls(c.owner)
                        is IrTypeParameterSymbol ->
                            "T:" +
                                ty(c.owner.superTypes.firstOrNull() ?: t.makeNotNull())
                                    .take(80)
                                    .let { if (it.contains("T:T:T:")) "T" else it }
                        else -> "?"
                    }
                if (t.isMarkedNullable()) "$s?" else s
            }
            else -> "dyn"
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

    fun parent(d: IrDeclaration): String =
        when (val p = d.parent) {
            is IrClass -> cls(p) + "."
            is IrFile ->
                p.packageFqName.asString() +
                    "/" +
                    (if (
                        d is IrDeclarationWithVisibility &&
                            d.visibility == DescriptorVisibilities.PRIVATE
                    )
                        p.name + "/"
                    else "")
            is IrPackageFragment -> p.packageFqName.asString() + "/"
            is IrFunction -> fn(p) + "/"
            else -> "?/"
        }

    fun fn(f: IrFunction): String =
        parent(f) +
            f.name.asString() +
            f.parameters
                .filter { it.kind != IrParameterKind.DispatchReceiver }
                .joinToString(",", "(", ")") {
                    (if (it.kind == IrParameterKind.ExtensionReceiver) "@" else "") + ty(it.type)
                } +
            ":" +
            ty(f.returnType) +
            if (f is IrSimpleFunction && f.isSuspend) "!s" else ""

    fun member(f: IrSimpleFunction): String =
        f.name.asString() +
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
            ?.let { "@" + ty(it.type) } ?: ""

    fun prop(p: IrProperty): String = parent(p) + p.name.asString() + recv(p)

    fun touch(f: IrFile): String =
        "touch:" + f.packageFqName.asString() + "/" + f.fileEntry.name.substringAfterLast('/')

    fun fld(f: IrField): String = parent(f) + f.name + recv(f.correspondingPropertySymbol?.owner)
}

val IrFunction.isSusp
    get() = this is IrSimpleFunction && isSuspend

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

fun sha(s: String): String =
    MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).take(8).joinToString("") {
        "%02x".format(it)
    }
