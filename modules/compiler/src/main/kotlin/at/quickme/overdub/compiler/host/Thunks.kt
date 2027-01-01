@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.host

import at.quickme.overdub.compiler.FILE_ORDER
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Native
import at.quickme.overdub.compiler.codegen.OVERDUB_SAVED
import at.quickme.overdub.compiler.codegen.Unsupported
import at.quickme.overdub.compiler.codegen.allOverridden
import at.quickme.overdub.compiler.codegen.args
import at.quickme.overdub.compiler.codegen.created
import at.quickme.overdub.compiler.codegen.fill
import at.quickme.overdub.compiler.codegen.hasInit
import at.quickme.overdub.compiler.codegen.isAny
import at.quickme.overdub.compiler.codegen.isInterop
import at.quickme.overdub.compiler.codegen.isJavaClass
import at.quickme.overdub.compiler.codegen.isJavaCollectionMember
import at.quickme.overdub.compiler.codegen.isNativePointed
import at.quickme.overdub.compiler.codegen.isToArray
import at.quickme.overdub.compiler.codegen.keeps
import at.quickme.overdub.compiler.codegen.kindOf
import at.quickme.overdub.compiler.codegen.no
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.codegen.root
import org.jetbrains.kotlin.backend.common.extensions.IrPluginContext
import org.jetbrains.kotlin.backend.common.lower.DeclarationIrBuilder
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.builders.*
import org.jetbrains.kotlin.ir.builders.declarations.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.expressions.impl.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.types.impl.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.util.isNullable
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.name.*

private const val SLOT_BITS = 6

/** How many calls one dispatcher has room for. */
internal const val SLOTS = 1 shl SLOT_BITS

/** Estimated size at which a dispatcher is full. HotSpot never compiles more than 8,000 bytes. */
private const val DISPATCHER_SIZE = 3800

/** Bytes of JVM code for the body of a library inline function, which the plugin does not see. */
private const val INLINED = 250

/** What Java calls the properties of Kotlin's collections. */
private val JAVA_NAMES =
    mapOf("size" to "size", "keys" to "keySet", "values" to "values", "entries" to "entrySet")
private val C_VALUE = FqName("kotlinx.cinterop.CValue")
private val C_STRUCT = FqName("kotlinx.cinterop.internal.CStruct")

/**
 * Generates the direct native calls (thunks) and the bridge classes into a module of the app.
 *
 * @param part the host object if this is not the module that starts the app
 * @param tag at the end of every generated name, so that no other module has the same one
 */
class Thunks(
    val ctx: IrPluginContext,
    val g: Gen,
    val hostFile: IrFile,
    val jvm: Boolean,
    private val part: IrClass? = null,
    private val tag: String = "",
) {
    val b = ctx.irBuiltIns

    fun rt(n: String) =
        ctx.referenceFunctions(CallableId(FqName("at.quickme.overdub"), Name.identifier(n)))
            .singleOrNull()
            ?: error(
                "Overdub: the runtime of this app has no '$n', so another version of Overdub built it, and this one cannot make an update for it. Use the version from the store build or ship a new store build"
            )

    private val rd =
        listOf(
                "overdubO",
                "overdubZ",
                "overdubB",
                "overdubS",
                "overdubC",
                "overdubI",
                "overdubJ",
                "overdubF",
                "overdubD",
            )
            .map { rt(it) }
    private val wr =
        listOf(
                "overdubRO",
                "overdubRZ",
                "overdubRB",
                "overdubRS",
                "overdubRC",
                "overdubRI",
                "overdubRJ",
                "overdubRF",
                "overdubRD",
            )
            .map { rt(it) }
    val ioType =
        ctx.referenceClass(ClassId(FqName("at.quickme.overdub"), Name.identifier("IO")))!!
            .owner
            .defaultType
    private val iobj =
        ctx.referenceClass(ClassId(FqName("at.quickme.overdub"), Name.identifier("IObj")))!!
    val ids = LinkedHashMap<String, Int>()
    val bmIds = LinkedHashMap<String, Int>()

    /** Members that an update cannot override below a bridge class, by the name of that class. */
    val fixedMembers = LinkedHashMap<String, LinkedHashSet<String>>()
    private val arrT = b.arrayClass.typeWith(b.anyNType)
    private val lngT = b.longArray.owner.defaultType
    val failed = LinkedHashMap<String, String>()

    /** How many functions have an entry check. */
    var nFns = 0
        private set

    fun erase(t: IrType): IrType {
        if (t !is IrSimpleType) return b.anyNType
        val c = t.classifier
        val r =
            when (c) {
                is IrTypeParameterSymbol -> {
                    val e = erase(c.owner.superTypes.firstOrNull() ?: b.anyNType)
                    if (t.isMarkedNullable()) e.makeNullable() else e
                }
                is IrClassSymbol ->
                    if (t.arguments.isEmpty()) t
                    else if (c == b.arrayClass) {
                        val a = (t.arguments[0] as? IrTypeProjection)?.type
                        if (a == null) t
                        else
                            c.typeWithArguments(
                                    listOf(
                                        makeTypeProjection(
                                            erase(a),
                                            (t.arguments[0] as IrTypeProjection).variance,
                                        )
                                    )
                                )
                                .let { if (t.isMarkedNullable()) it.makeNullable() else it }
                    } else
                        c.starProjectedType.let {
                            if (t.isMarkedNullable()) it.makeNullable() else it
                        }
                else -> b.anyNType
            }
        return r.removeAnnotations()
    }

    private class Env(val o: IrValueParameter, val p: IrValueParameter, val bs: IrValueParameter)

    private fun IrBuilderWithScope.at(e: Env, j: Int): IrExpression =
        if (j == 0) irGet(e.bs) else irCallOp(b.intPlus(), b.intType, irGet(e.bs), irInt(j))

    private fun IrBuiltIns.intPlus() =
        intClass.owner.functions
            .single { it.name.asString() == "plus" && it.parameters[1].type.isInt() }
            .symbol

    private fun IrBuilderWithScope.read(e: Env, j: Int, t: IrType): IrExpression {
        val k = kindOf(t)
        val c = irCall(rd[k])
        c.arguments[0] = irGet(if (k == 0) e.o else e.p)
        c.arguments[1] = at(e, j)
        if (k != 0) return c
        val et = erase(t)
        return if (et.isNullableAny()) c
        else if (jvm || isVal(et)) castArgument(c, et) else irImplicitCast(c, et)
    }

    /** JVM: `value!! as T` keeps both checks without a separate error string for each T. */
    private fun IrBuilderWithScope.castArgument(value: IrExpression, t: IrType): IrExpression {
        if (!jvm || t.isNullable() || t.isNothing()) return castTo(value, t)
        if (t.needsImplicitCast()) return irImplicitCast(value, t)
        val checked = irCall(b.checkNotNullSymbol, b.anyType)
        checked.typeArguments[0] = b.anyType
        checked.arguments[0] = value
        return irAs(checked, t)
    }

    private fun isVal(t: IrType): Boolean =
        t.classOrNull?.owner?.let {
            it.isValue ||
                it.name.asString().let { n ->
                    n == "UInt" || n == "ULong" || n == "UByte" || n == "UShort"
                }
        } == true || kindOf(t.makeNotNull()) != 0

    private fun IrBuilderWithScope.write(e: Env, t: IrType, v: IrExpression): IrExpression {
        if (t.isUnit() || t.isNothing()) return v
        val k = kindOf(t)
        val c = irCall(wr[k])
        c.arguments[0] = irGet(if (k == 0) e.o else e.p)
        c.arguments[1] = at(e, 0)
        c.arguments[2] = v
        return c
    }

    private fun IrBuilderWithScope.callOf(
        fn: IrSimpleFunction,
        n: Native,
        e: Env,
        sup: IrClassSymbol? = null,
    ): IrExpression {
        val c =
            IrCallImpl.fromSymbolOwner(-1, -1, retType(fn, n), fn.symbol).also {
                it.superQualifierSymbol = sup
            }
        for (i in fn.typeParameters.indices) c.typeArguments[i] =
            n.targs.getOrNull(i) ?: bound(fn.typeParameters[i])
        fill(fn, c, n, e, 0)
        return c
    }

    private fun bound(p: IrTypeParameter): IrType = erase(p.superTypes.firstOrNull() ?: b.anyNType)

    private fun retType(fn: IrSimpleFunction, n: Native): IrType {
        val rt = fn.returnType
        val c = (rt as? IrSimpleType)?.classifier
        if (c is IrTypeParameterSymbol && n.targs.isNotEmpty() && c.owner.parent === fn) {
            return n.targs[c.owner.index].let {
                if (rt.isMarkedNullable()) it.makeNullable() else it
            }
        }
        if (n.targs.isNotEmpty() && rt is IrSimpleType && rt.arguments.isNotEmpty())
            return rt.substitute(
                fn.typeParameters.mapIndexed { i, p -> p.symbol to n.targs[i] }.toMap()
            )
        return erase(rt)
    }

    private fun IrBuilderWithScope.fill(
        fn: IrFunction,
        c: IrFunctionAccessExpression,
        n: Native,
        e: Env,
        from: Int,
    ) {
        var j = from
        for ((i, p) in fn.parameters.withIndex()) {
            if (n.mask and (1L shl i) != 0L) continue
            val cl = (p.type as? IrSimpleType)?.classifier
            val t =
                if (
                    p.kind == IrParameterKind.DispatchReceiver &&
                        fn.parent is IrClass &&
                        fn !is IrConstructor
                )
                    (fn.parent as IrClass).symbol.starProjectedType
                else if (
                    cl is IrTypeParameterSymbol && cl.owner.parent === fn && n.targs.isNotEmpty()
                )
                    n.targs[cl.owner.index]
                else if (n.targs.isNotEmpty() && p.varargElementType != null)
                    p.type.substitute(
                        fn.typeParameters.mapIndexed { x, q -> q.symbol to n.targs[x] }.toMap()
                    )
                else p.type
            @Suppress("UNCHECKED_CAST") val cst = (n.extra as? Map<Int, Int>)?.get(i)
            if (cst != null) {
                c.arguments[i] = irInt(cst)
                j++
                continue
            }
            c.arguments[i] =
                if (cl is IrTypeParameterSymbol && cl.owner.parent === fn && n.targs.isNotEmpty())
                    readT(e, j, t)
                else if (n.targs.isNotEmpty() && p.varargElementType != null) {
                    val x = irCall(rd[0])
                    x.arguments[0] = irGet(e.o)
                    x.arguments[1] = at(e, j)
                    castArgument(x, t)
                } else read(e, j, t)
            j++
        }
    }

    private fun IrBuilderWithScope.readT(e: Env, j: Int, t: IrType): IrExpression {
        val c = irCall(rd[0])
        c.arguments[0] = irGet(e.o)
        c.arguments[1] = at(e, j)
        return if (t.isNullableAny()) c else castArgument(c, t)
    }

    private fun IrBuilderWithScope.emit(n: Native, e: Env, file: IrFile): IrExpression {
        if (g.clr) {
            // Dotkt represents a star projection by an interface without backing fields.
            val owner = (n.target as? IrField)?.parent as? IrClass ?: n.target as? IrClass
            if (
                n.kind in setOf("gf", "sf", "gx", "sx", "isinit") &&
                    owner?.typeParameters?.isNotEmpty() == true
            )
                throw Unsupported("CLR cannot access a field through star-projected " + owner.name)
        } else if (!jvm)
            when (val t = n.target) {
                is IrFunction -> checkInterop(t)
                is IrClass -> checkDeclared(t)
                is IrType -> t.classOrNull?.owner?.let(::checkDeclared)
            }
        return expression(n, e, file)
    }

    /** C and Objective-C headers can name a class without describing it. */
    private fun checkDeclared(c: IrClass) {
        val p = c.packageFqName?.asString() ?: return
        if (p.startsWith("cnames.") || p.startsWith("objcnames."))
            throw Unsupported("${c.name} is only a forward declaration")
    }

    /**
     * What Kotlin/Native refuses when C or Objective-C is called. The compiler reports it as an
     * error, so it must not get that far.
     */
    private fun checkInterop(f: IrFunction) {
        if (f is IrConstructor && f.parentAsClass.isNativePointed())
            throw Unsupported("${f.parentAsClass.name}: only C code can create it")
        if (f.isInterop() && f.parameters.any { it.varargElementType != null })
            throw Unsupported("${f.name}: variable number of arguments")
        // structs with bit fields, for example
        fun check(t: IrType) {
            val arguments = (t as? IrSimpleType)?.arguments?.mapNotNull { it.typeOrNull } ?: return
            if (t.classFqName == C_VALUE)
                for (x in arguments) if (x.classOrNull?.owner?.hasAnnotation(C_STRUCT) == false)
                    throw Unsupported("${f.name}: C struct ${x.classFqName} has no simple layout")
            arguments.forEach(::check)
        }
        f.parameters.forEach { check(it.type) }
        check(f.returnType)
    }

    private fun IrBuilderWithScope.expression(n: Native, e: Env, file: IrFile): IrExpression =
        when (n.kind) {
            "call" -> {
                val fn = n.target as IrSimpleFunction
                if (n.suspend) callOf(fn, n, e)
                else
                    write(
                        e,
                        if (n.targs.isNotEmpty())
                            (if (kindOf(fn.returnType) != 0 || fn.returnType.isUnit()) fn.returnType
                            else b.anyNType)
                        else fn.returnType,
                        callOf(fn, n, e),
                    )
            }
            "new" -> {
                val ct = n.target as IrConstructor
                val cl = ct.parentAsClass
                val c = irCall(ct.symbol, cl.symbol.starProjectedType)
                for (i in 0 until c.typeArguments.size) c.typeArguments[i] =
                    n.targs.getOrNull(i)
                        ?: cl.typeParameters.getOrNull(i)?.let { bound(it) }
                        ?: b.anyNType
                if (cl.name.asString() == "Array" && n.targs.isNotEmpty())
                    c.type = cl.symbol.typeWith(n.targs)
                fill(ct, c, n, e, 0)
                writeO(e, c)
            }
            "touch" -> irUnit()
            "obj" -> writeO(e, irGetObject((n.target as IrClass).symbol))
            "entry" -> {
                val x = n.target as IrEnumEntry
                writeO(e, IrGetEnumValueImpl(-1, -1, x.parentAsClass.defaultType, x.symbol))
            }
            "is" -> {
                val c = irCall(wr[1])
                c.arguments[0] = irGet(e.p)
                c.arguments[1] = at(e, 0)
                c.arguments[2] =
                    irIs(
                        irCall(rd[0]).also {
                            it.arguments[0] = irGet(e.o)
                            it.arguments[1] = at(e, 0)
                        },
                        (n.target as? IrClass)?.symbol?.starProjectedType
                            ?: erase(n.target as IrType),
                    )
                c
            }
            "kcls" -> {
                val t = erase(n.target as IrType).makeNotNull()
                writeO(
                    e,
                    IrClassReferenceImpl(-1, -1, b.kClassClass.typeWith(t), t.classOrNull!!, t),
                )
            }
            // Kotlin/Native: a direct field read on a value class gets the box instead of the
            // content; its getter (which stays native, see Plugin.kt) unboxes correctly (from
            // verify-realapp)
            "gf" -> {
                val f = n.target as IrField
                val vg =
                    if (!jvm && (f.parent as? IrClass)?.isValue == true)
                        f.correspondingPropertySymbol?.owner?.getter
                    else null
                if (vg != null) {
                    val c = irCall(vg.symbol, vg.returnType)
                    c.arguments[0] = read(e, 0, (f.parent as IrClass).defaultType)
                    return write(e, f.type, c)
                }
                wide(f)
                write(
                    e,
                    f.type,
                    IrGetFieldImpl(
                        -1,
                        -1,
                        f.symbol,
                        erase(f.type),
                        if (f.isStatic || f.parent !is IrClass) null
                        else read(e, 0, (f.parent as IrClass).symbol.starProjectedType),
                        null,
                        null,
                    ),
                )
            }
            "zero" -> {
                writeO(e, (n.extra as IrExpression).deepCopyWithoutPatchingParents())
            }
            "coerce" -> {
                val c = (n.extra as IrCall).deepCopyWithoutPatchingParents()
                c.arguments[0] = read(e, 0, n.target as IrType)
                write(e, c.type, c)
            }
            "gx" ->
                writeO(
                    e,
                    (n.target as IrClass).let { c ->
                        irGetField(read(e, 0, c.symbol.starProjectedType), addedField(c))
                    },
                )
            "sx" ->
                (n.target as IrClass).let { c ->
                    irSetField(
                        read(e, 0, c.symbol.starProjectedType),
                        addedField(c),
                        read(e, 1, b.anyNType),
                    )
                }
            "raw" -> {
                val c = n.target as IrClass
                val ct = createdBy(n)
                val x = irCall(ct.symbol, c.symbol.starProjectedType)
                for (i in 0 until x.typeArguments.size) x.typeArguments[i] =
                    c.typeParameters.getOrNull(i)?.let { bound(it) } ?: b.anyNType
                for ((i, p) in ct.parameters.withIndex()) x.arguments[i] =
                    if (i == ct.parameters.size - 1) irNull() else read(e, i, p.type)
                writeO(e, x)
            }
            "isinit" -> {
                val f = n.target as IrField
                wide(f)
                val c = irCall(wr[1])
                c.arguments[0] = irGet(e.p)
                c.arguments[1] = at(e, 0)
                c.arguments[2] =
                    irNotEquals(
                        IrGetFieldImpl(
                            -1,
                            -1,
                            f.symbol,
                            erase(f.type).makeNullable(),
                            if (f.isStatic || f.parent !is IrClass) null
                            else read(e, 0, (f.parent as IrClass).symbol.starProjectedType),
                            null,
                            null,
                        ),
                        irNull(),
                    )
                c
            }
            "sf" -> {
                val f = n.target as IrField
                wide(f)
                if (jvm && f.isFinal) f.isFinal = false // fields of libraries cannot be changed
                val st = f.isStatic || f.parent !is IrClass
                IrSetFieldImpl(
                    -1,
                    -1,
                    f.symbol,
                    if (st) null else read(e, 0, (f.parent as IrClass).symbol.starProjectedType),
                    read(e, if (st) 0 else 1, f.type),
                    b.unitType,
                    null,
                    null,
                )
            }
            "sam" -> {
                val t = (n.target as IrType)
                val c = t.classOrNull!!
                val et = c.typeWithArguments(c.owner.typeParameters.map { bound(it) })
                val ft = n.extra as IrType
                writeO(
                    e,
                    IrTypeOperatorCallImpl(
                        -1,
                        -1,
                        et,
                        IrTypeOperator.SAM_CONVERSION,
                        et,
                        irImplicitCast(
                            irCall(rd[0]).also {
                                it.arguments[0] = irGet(e.o)
                                it.arguments[1] = at(e, 0)
                            },
                            eraseFn(ft),
                        ),
                    ),
                )
            }
            "arr" -> {
                val t = erase(n.target as IrType).makeNotNull()
                val c = irCall(b.arrayOfNulls, b.arrayClass.typeWith(t.makeNullable()))
                c.typeArguments[0] = t
                c.arguments[0] = read(e, 0, b.intType)
                writeO(e, c)
            }
            "outer" -> {
                val c = n.target as IrClass
                val m = outerFn(c)
                val x = irCall(m.symbol)
                x.arguments[0] = read(e, 0, c.symbol.starProjectedType)
                writeO(e, x)
            }
            "bridge" -> {
                val br = bridgeFor(n, file)
                val c = irCall(br.constructors.single().symbol)
                c.arguments[0] = read(e, 0, ioType)
                (n.target as IrConstructor?)?.let { ct ->
                    var j = 1
                    for ((i, p) in ct.parameters.withIndex()) if (n.mask and (1L shl i) == 0L) {
                        c.arguments[j] = read(e, j, p.type)
                        j++
                    }
                }
                writeO(e, c)
            }
            "superA",
            "superB",
            "protA",
            "protB" -> {
                val classes = (n.extra as? IrClass)?.let { listOf(it to n.sup) } ?: bridgesWith(n)
                if (classes.isEmpty()) no("bridge missing for ${n.key}")
                val calls = classes.map { (c, sup) ->
                    val m =
                        when (val t = n.target) {
                            is IrField -> fieldFn(c, t, n.mask != 0L)
                            else -> superFn(c, t as IrSimpleFunction, sup)
                        }
                    irCall(m.symbol).also { x ->
                        for (i in m.parameters.indices) x.arguments[i] =
                            read(e, i, m.parameters[i].type)
                    }
                }
                val type = calls[0].type
                val x =
                    if (calls.size == 1) calls[0]
                    else
                        irWhen(
                            type,
                            classes.zip(calls).dropLast(1).map { (of, call) ->
                                irBranch(irIs(read(e, 0, b.anyNType), of.first.defaultType), call)
                            } + irElseBranch(calls.last()),
                        )
                if (n.suspend) x else write(e, type, x)
            }
            else -> no(n.kind)
        }

    private fun eraseFn(t: IrType): IrType {
        val s = t as IrSimpleType
        return (s.classifier as IrClassSymbol).typeWith(s.arguments.map { b.anyNType })
    } // one thunk serves every use of the interface, so no type arguments of the first one

    private fun IrBuilderWithScope.writeO(e: Env, v: IrExpression): IrExpression {
        val c = irCall(wr[0])
        c.arguments[0] = irGet(e.o)
        c.arguments[1] = at(e, 0)
        c.arguments[2] = v
        return c
    }

    /**
     * JVM: thunks of another class need the field; two private delegates may share a name, public
     * ones may not. Private Native fields stay private, thunks live in the same file.
     */
    private val wideNames = HashSet<String>()
    private var renamed = 0

    private fun wide(f: IrField) {
        if (jvm && f.visibility == DescriptorVisibilities.PRIVATE) {
            f.visibility = DescriptorVisibilities.PUBLIC
            if (!wideNames.add(Keys.parent(f) + f.name))
                f.name = Name.identifier(f.name.asString() + "\$x" + renamed++)
        }
    }

    // ---- what every class of the app gets so that a patch can extend it
    private val addedFields = HashMap<IrClass, IrField>()

    /** Holds the fields that a patch adds; null as long as there are none. */
    private fun addedField(c: IrClass): IrField =
        addedFields.getOrPut(c) {
            // the thunks of Kotlin/Native are in the same file, those of the JVM may not be
            val v = if (jvm) DescriptorVisibilities.PUBLIC else DescriptorVisibilities.PRIVATE
            val p = c.addProperty {
                name = Name.identifier("overdub\$added")
                isVar = true
                visibility = v
            }
            p.addBackingField {
                type = b.anyNType
                visibility = v
                isFinal = false
            }
        }

    private val created = HashMap<String, IrConstructor>()
    private val createdMark =
        ctx.referenceClass(
                ClassId(FqName("at.quickme.overdub"), Name.identifier("OverdubCreated"))
            )!!
            .owner
            .defaultType
            .makeNullable()

    /** A constructor that calls the super constructor and leaves the rest to the patch. */
    private fun createdBy(n: Native): IrConstructor =
        created.getOrPut(n.key) {
            val c = n.target as IrClass
            val sup = n.extra as IrConstructor
            val ct = c.addConstructor {
                returnType = c.defaultType
                visibility = DescriptorVisibilities.PUBLIC
            }
            val ps =
                sup.parameters
                    .withIndex()
                    .filter { n.mask and (1L shl it.index) == 0L }
                    .map { (i, p) -> i to ct.addValueParameter("p$i", erase(p.type)) }
            ct.addValueParameter("overdub", createdMark)
            ct.body =
                DeclarationIrBuilder(ctx, ct.symbol).irBlockBody {
                    val d = irDelegatingConstructorCall(sup)
                    for (i in 0 until d.typeArguments.size) d.typeArguments[i] =
                        sup.parentAsClass.typeParameters.getOrNull(i)?.let { bound(it) }
                            ?: b.anyNType
                    for ((i, p) in ps) d.arguments[i] = irGet(p)
                    +d
                }
            ct
        }

    private val outers = HashMap<IrClass, IrSimpleFunction>()

    private fun outerFn(c: IrClass) =
        outers.getOrPut(c) {
            val o = c.parentAsClass
            val f =
                c.addFunction(
                    "overdub\$outer${outers.size}$tag",
                    o.defaultType,
                    Modality.FINAL,
                    DescriptorVisibilities.PUBLIC,
                )
            f.body =
                DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                    +irReturn(irGet(o.thisReceiver!!))
                }
            f
        }

    private var sn = 0
    private val supers = HashMap<Triple<IrClass, IrDeclaration, Any?>, IrSimpleFunction>()

    /**
     * What stands before `super` in [c] for a call of [fn] in [sup]. That can be below a class that
     * only the update has, with a library class above it. Only that one is above [c], too.
     */
    private fun above(c: IrClass, fn: IrSimpleFunction, sup: IrClassSymbol?): IrClassSymbol? {
        if (sup == null || c.isSubclassOf(sup.owner)) return sup
        return c.superTypes
            .mapNotNull { it.classOrNull }
            .firstOrNull {
                fn.parentAsClass.isAny() || it.owner.isSubclassOf(fn.parentAsClass)
            } ?: no("${sup.owner.name} is not above the class for ${fn.name}")
    }

    /**
     * A public function of [c] that calls [fn] of this object: the version of [above], or the
     * overridden one if [above] is null.
     */
    private fun superFn(c: IrClass, fn: IrSimpleFunction, above: IrClassSymbol?): IrSimpleFunction {
        val sup = above(c, fn, above)
        return supers.getOrPut(Triple(c, fn, sup)) {
            val f =
                c.addFunction(
                    "overdub\$super${sn++}$tag",
                    erase(fn.returnType),
                    Modality.FINAL,
                    DescriptorVisibilities.PUBLIC,
                    isSuspend = fn.isSuspend,
                )
            for (p in fn.parameters.drop(1)) f.addValueParameter(
                p.name.asString().filter { it.isLetterOrDigit() }.ifEmpty { "p" },
                erase(p.type),
            )
            f.body =
                DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                    // a protected member needs the version that the class itself has, otherwise the
                    // receiver counts as an object of the library class
                    val own =
                        (sup?.owner ?: c)
                            .declarations
                            .flatMap { d ->
                                when (d) {
                                    is IrSimpleFunction -> listOf(d)
                                    is IrProperty -> listOfNotNull(d.getter, d.setter)
                                    else -> emptyList()
                                }
                            }
                            .firstOrNull {
                                it.real() === fn || sup == null && fn in it.allOverridden()
                            }
                    val x = irCall((own ?: fn).symbol, erase(fn.returnType))
                    (x as IrCall).superQualifierSymbol = sup
                    for (i in fn.typeParameters.indices) x.typeArguments[i] =
                        bound(fn.typeParameters[i])
                    for (i in f.parameters.indices) x.arguments[i] = irGet(f.parameters[i])
                    +irReturn(x)
                }
            f
        }
    }

    /** A public function of [c] that reads or writes the protected library field [fl]. */
    private fun fieldFn(c: IrClass, fl: IrField, set: Boolean) =
        supers.getOrPut(Triple(c, fl, set)) {
            val t = erase(fl.type)
            val f =
                c.addFunction(
                    "overdub\$super${sn++}$tag",
                    if (set) b.unitType else t,
                    Modality.FINAL,
                    DescriptorVisibilities.PUBLIC,
                )
            val v = if (set) f.addValueParameter("v", t) else null
            f.body =
                DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                    val self = irGet(f.parameters[0])
                    if (v != null) +irSetField(self, fl, irGet(v))
                    else +irReturn(irGetField(self, fl, t))
                }
            f
        }

    // ---- bridge classes: native subclass whose methods run bytecode
    val bridges = LinkedHashMap<String, IrClass>()

    private fun objc(c: IrClass): Boolean =
        c.kotlinFqName.asString() == "kotlinx.cinterop.ObjCObject" ||
            c.superTypes.any { t -> t.classOrNull?.owner?.let { objc(it) } == true }

    /**
     * The bridge classes whose objects the entry point [n] can get, and what stands before `super`
     * in them.
     */
    private fun bridgesWith(n: Native): List<Pair<IrClass, IrClassSymbol?>> {
        // Each constructor of the class above has one of its own.
        val own = bridges.filterKeys { it.substringBefore('#') == n.extra }.values.toList()
        val fn = n.target as? IrSimpleFunction
        if (own.isEmpty() || fn == null) return own.map { it to n.sup }
        val sup = above(own[0], fn, n.sup)
        if (sup?.owner?.isInterface != true) return own.map { it to sup }
        // A class below the one with the call can have more interfaces, but not fewer. With a
        // library class above it, it has the same ones.
        val all = own[0].superTypes.mapNotNull { it.classOrNull?.owner }.filter { it.isInterface }
        val more =
            if (!(n.extra as String).startsWith(ONLY_INTERFACES)) emptyList()
            else
                bridges
                    .filterKeys { it.startsWith(ONLY_INTERFACES) }
                    .values
                    .filter { c ->
                        c !in own && all.all { c.isSubclassOf(it) }
                    }
        val classes = own + more
        for (c in classes) if (!c.names(sup)) checkNameable(sup.owner, c.getPackageFragment())
        for (c in classes) name(c, sup)
        return classes.map { it to sup }
    }

    private fun IrClass.names(x: IrClassSymbol) = superTypes.any { it.classOrNull == x }

    /** The JVM only allows a super call to an interface that the class [c] names itself. */
    private fun name(c: IrClass, x: IrClassSymbol) {
        if (c.names(x)) return
        c.superTypes += checkNotNull(typeAbove(c.superTypes, x))
        permit(c, x.owner)
    }

    /** The type that [x] has above [types]. */
    private fun typeAbove(types: List<IrType>, x: IrClassSymbol): IrType? =
        types.firstOrNull { it.classOrNull == x }
            ?: types.firstNotNullOfOrNull { t ->
                val c = t.classOrNull?.owner ?: return@firstNotNullOfOrNull null
                val args =
                    c.typeParameters
                        .zip((t as IrSimpleType).arguments) { p, a ->
                            p.symbol to (a.typeOrNull ?: bound(p))
                        }
                        .toMap()
                typeAbove(c.superTypes.map { it.substitute(args) }, x)
            }

    /** The JVM does not load a class that extends one it may not see. */
    private fun checkNameable(x: IrClass, from: IrPackageFragment) {
        if (
            jvm &&
                !x.visibility.isPublicAPI &&
                x.visibility != DescriptorVisibilities.INTERNAL &&
                x.getPackageFragment().packageFqName != from.packageFqName
        )
            no("${x.name} is only visible in its package")
    }

    /** The JVM only loads a class below a sealed one that is in its list. */
    private fun permit(c: IrClass, above: IrClass) {
        if (above.modality == Modality.SEALED) above.sealedSubclasses += c.symbol
    }

    private fun bridgeFor(n: Native, file: IrFile): IrClass =
        bridges.getOrPut(n.key) {
            val before = file.declarations.size
            try {
                bridge(n, file)
            } catch (e: Exception) {
                // The next one gets the same name.
                val failed = file.declarations.drop(before)
                file.declarations.removeAll(failed)
                val info = n.extra as Pair<*, *>
                for (x in listOf(info.first) + info.second as List<*>) if (x is IrClass)
                    x.sealedSubclasses =
                        x.sealedSubclasses.filter { s -> failed.none { it.symbol == s } }
                throw e
            }
        }

    private fun bridge(n: Native, file: IrFile): IrClass {
        @Suppress("UNCHECKED_CAST") val info = n.extra as Pair<IrClass?, List<IrClass>>
        val sc = n.target as IrConstructor?
        val root = info.first
        if (!jvm && (listOfNotNull(root) + info.second).any { objc(it) })
            no(
                "bridge for an Objective-C class or protocol"
            ) // a Kotlin/Native class cannot have Kotlin and Objective-C supertypes (from
        // verify-realapp)
        for (x in listOfNotNull(root) + info.second) checkNameable(x, file)
        val c =
            ctx.irFactory.buildClass {
                name = Name.identifier("OverdubBridge${bridges.size}$tag")
                kind = ClassKind.CLASS
                modality = Modality.FINAL
                visibility = DescriptorVisibilities.PUBLIC
            }
        c.parent = file
        file.declarations.add(c)
        c.createThisReceiverParameter()
        fun inst(i: IrClass) =
            if (i.typeParameters.isEmpty()) i.defaultType
            else i.symbol.typeWith(i.typeParameters.map { bound(it) })
        c.superTypes =
            listOf(root?.let { inst(it) } ?: b.anyType) +
                info.second.map { inst(it) } +
                iobj.owner.defaultType
        for (x in listOfNotNull(root) + info.second) permit(c, x)
        val h = c.addField("overdub\$h", ioType, DescriptorVisibilities.PRIVATE)
        val ct = c.addConstructor {
            isPrimary = true
            returnType = c.defaultType
            visibility = DescriptorVisibilities.PUBLIC
        }
        val hp = ct.addValueParameter("h", ioType)
        val sp =
            sc?.parameters
                ?.withIndex()
                ?.filter { n.mask and (1L shl it.index) == 0L }
                ?.map { (i, p) -> i to ct.addValueParameter("p$i", erase(p.type)) }
                .orEmpty()
        ct.body =
            DeclarationIrBuilder(ctx, ct.symbol).irBlockBody {
                +irSetField(irGet(c.thisReceiver!!), h, irGet(hp))
                val sup = sc ?: b.anyClass.owner.constructors.single()
                val d = irDelegatingConstructorCall(sup)
                for (i in 0 until d.typeArguments.size) d.typeArguments[i] =
                    root!!.typeParameters.getOrNull(i)?.let { bound(it) } ?: b.anyNType
                for ((i, p) in sp) d.arguments[i] = irGet(p)
                +d
                +IrInstanceInitializerCallImpl(-1, -1, c.symbol, b.unitType)
            }
        val oh = iobj.owner.functions.single { it.name.asString() == "overdubH" }
        c.addFunction("overdubH", ioType, Modality.FINAL, DescriptorVisibilities.PUBLIC).also { f ->
            f.overriddenSymbols = listOf(oh.symbol)
            f.body =
                DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                    +irReturn(irGetField(irGet(f.dispatchReceiverParameter!!), h))
                }
        }
        // An entry of an enum, see `Gen.ofEntries`. Java looks for this function by its name.
        if (info.second.map { it.kotlinFqName.asString() }.containsAll(ENTRY))
            c.addFunction("writeReplace", b.anyType, Modality.FINAL, DescriptorVisibilities.PUBLIC)
                .also { f ->
                    f.body =
                        DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                            val saved = irCall(rt(OVERDUB_SAVED))
                            saved.arguments[0] = irGetField(irGet(f.dispatchReceiverParameter!!), h)
                            +irReturn(saved)
                        }
                }
        // collect overridable members, most derived declaration first
        val groups = LinkedHashMap<String, ArrayList<IrSimpleFunction>>()
        val seen = HashSet<IrClass>()
        fun walk(x: IrClass) {
            if (!seen.add(x)) return
            for (d in x.declarations) {
                val fs =
                    when (d) {
                        is IrSimpleFunction -> listOf(d)
                        is IrProperty -> listOfNotNull(d.getter, d.setter)
                        else -> emptyList()
                    }
                for (f in fs) if (
                    !f.isFakeOverride &&
                        f.dispatchReceiverParameter != null &&
                        f.visibility != DescriptorVisibilities.PRIVATE
                )
                    groups.getOrPut(memKey(f)) { ArrayList() }.add(f)
            }
            for (s in x.superTypes) s.classOrNull?.owner?.let { walk(it) }
        }
        (listOfNotNull(root) + info.second).forEach { walk(it) }
        if (root == null) walk(b.anyClass.owner)
        // A member that one of the others overrides leads there already. A method of its own
        // would be the second one with the signature that the compiler generates for that.
        val below = groups.values.flatten().associateWith { it.allOverridden().toSet() - it }
        val led = below.values.flatMapTo(HashSet()) { it }
        val sigs = LinkedHashMap<String, ArrayList<IrSimpleFunction>>()
        for (l in groups.values) {
            val tops = l.filter { it !in led }
            // Two members can look the same without their type arguments although only one of
            // them is overridden by a member of another group.
            val own = l.filter { f -> f in tops || tops.any { f in below.getValue(it) } }
            if (own.isEmpty()) continue
            val r = own[0]
            sigs
                .getOrPut(
                    r.name.asString() +
                        r.parameters.drop(1).joinToString(",", "(", ")") {
                            Keys.ty(erase(it.type))
                        } +
                        r.isSuspend
                ) {
                    ArrayList()
                }
                .addAll(own)
        }
        // Kotlin compiles a call of `getOrDefault` through an interface below `Map<String, Int>`
        // to a method that does not exist.
        val maps =
            listOf(b.mapClass, b.mutableMapClass)
                .map { it.owner }
                .filter { jvm && c.isSubclassOf(it) && root?.isSubclassOf(it) != true }
        for (x in maps) name(c, x.symbol)
        // members the direct supertypes only inherit: they must count as overridden too,
        // otherwise the class gets the same method a second time
        val inherited =
            (listOfNotNull(root) + info.second + maps)
                .flatMap { x ->
                    x.declarations.flatMap { d ->
                        when (d) {
                            is IrSimpleFunction -> listOf(d)
                            is IrProperty -> listOfNotNull(d.getter, d.setter)
                            else -> emptyList()
                        }
                    }
                }
                .filter { it.isFakeOverride }
        val javaNames =
            sigs.values
                .filter { fs -> fs.any { it.isJavaCollectionMember() } }
                .mapNotNullTo(HashSet()) {
                    JAVA_NAMES[it[0].correspondingPropertySymbol?.owner?.name?.asString()]
                }
        for ((_, fs) in sigs) {
            fun fixed() =
                fixedMembers
                    .getOrPut(n.key.substringBefore('#')) { LinkedHashSet() }
                    .addAll(fs.map { "bm:" + Keys.fn(it) })
            // Without a super class the most derived version decides, not the one of Any.
            // With one, its code counts before an interface: `AbstractMutableList` has `add`
            // from both `MutableList` and the class of Java.
            val rep =
                if (root == null) fs.first { it !in led }
                else
                    fs.takeIf { fs[0].parentAsClass.isInterface }
                        ?.firstOrNull {
                            !it.parentAsClass.isInterface && it.modality != Modality.ABSTRACT
                        } ?: fs[0]
            if (fs.any { it.modality == Modality.FINAL }) continue
            // Kotlin/JVM generates `toArray` for the first Kotlin class that is a collection.
            // It
            // asks the members that a class of the update can override.
            val generated = jvm && rep.isToArray() && (root == null || root.isJavaClass())
            // `Hashtable` has both `size()` and the property. It is one method for Java.
            val twice =
                jvm &&
                    rep.correspondingPropertySymbol == null &&
                    rep.parameters.size == 1 &&
                    rep.name.asString() in javaNames
            if (generated || twice || jvm && root != null && isOfApp(root) && root.keeps(rep)) {
                fixed()
                continue
            }
            val over =
                (fs + inherited.filter { x -> x.allOverridden().any { it in fs } }).distinct()
            // Java shares its protected members with the package.
            val vis =
                if (rep.visibility.name == "protected_and_package") DescriptorVisibilities.PROTECTED
                else rep.visibility
            if (
                vis != DescriptorVisibilities.PUBLIC &&
                    vis != DescriptorVisibilities.PROTECTED &&
                    !g.isApp(rep)
            ) {
                if (rep.modality == Modality.ABSTRACT) no("abstract internal member ${rep.name}")
                fixed()
                continue
            }
            val key = "bm:" + Keys.fn(rep)
            val id = bmIds.getOrPut(key) { bmIds.size }
            for (f in fs) bmIds.getOrPut("bm:" + Keys.fn(f)) { id }
            // the direct supertype may fix type parameters: a Map<String, Int> has
            // remove(String)
            val like =
                over.firstOrNull { o ->
                    o.parentAsClass === root || o.parentAsClass in info.second
                } ?: rep
            val prop = rep.correspondingPropertySymbol?.owner
            val f =
                if (prop == null)
                    c.addFunction {
                        name = rep.name
                        returnType = erase(like.returnType)
                        modality = Modality.OPEN
                        visibility = vis
                        isSuspend = rep.isSuspend
                        isOperator = rep.isOperator
                        isInfix = rep.isInfix
                    }
                else {
                    val getter = prop.getter === rep
                    val pr =
                        c.declarations.filterIsInstance<IrProperty>().firstOrNull {
                            it.name == prop.name
                        }
                            ?: c.addProperty {
                                    name = prop.name
                                    isVar = prop.isVar
                                    modality = Modality.OPEN
                                    visibility = prop.visibility
                                }
                                .also {
                                    it.overriddenSymbols =
                                        over
                                            .mapNotNull { o -> o.correspondingPropertySymbol }
                                            .distinct()
                                }
                    ctx.irFactory
                        .buildFun {
                            name = rep.name
                            returnType = erase(like.returnType)
                            modality = Modality.OPEN
                            visibility = vis
                            origin = IrDeclarationOrigin.DEFINED
                        }
                        .also {
                            it.parent = c
                            it.correspondingPropertySymbol = pr.symbol
                            if (getter) pr.getter = it else pr.setter = it
                        }
                }
            if (rep.typeParameters.isNotEmpty())
                f.typeParameters =
                    rep.typeParameters.map { tp ->
                        tp.copyToWithoutSuperTypes(f).also {
                            it.superTypes = tp.superTypes.map { s -> erase(s) }
                        }
                    }
            // The type arguments have to be those of the supertypes above: Kotlin/Native
            // compares them, and Kotlin/JVM generates a second `iterator` next to one for
            // other elements.
            val exact =
                if (like.parentAsClass !== root && like.parentAsClass !in info.second) null
                else
                    like.parentAsClass.typeParameters.associate { it.symbol to bound(it) } +
                        like.typeParameters.zip(f.typeParameters) { x, y ->
                            x.symbol to y.defaultType
                        }
            fun type(t: IrType) = exact?.let { t.substitute(it).removeAnnotations() } ?: erase(t)
            f.returnType = type(like.returnType)
            f.parameters =
                listOf(f.createDispatchReceiverParameterWithClassParent()) +
                    like.parameters.drop(1).map { p ->
                        p.copyTo(
                            f,
                            type = type(p.type),
                            defaultValue = null,
                            varargElementType = p.varargElementType?.let { type(it) },
                        )
                    }
            f.overriddenSymbols = over.map { it.symbol }
            f.body =
                DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                    fun hh() = irGetField(irGet(f.parameters[0]), h)
                    val run =
                        irCall(rt(if (f.isSuspend) "overdubBridgeS" else "overdubBridge")).also {
                            it.arguments[0] = hh()
                            it.arguments[1] = irMember(id)
                            it.arguments[2] =
                                irVararg(b.anyNType, f.parameters.map { p -> irGet(p) })
                        }
                    fun res() = if (f.returnType.isUnit()) run else castTo(run, f.returnType)
                    // An interface can declare `equals` again. Every object still has one.
                    val ofAny =
                        fs.firstOrNull { it.parentAsClass.isAny() }
                            ?.takeIf { rep.modality == Modality.ABSTRACT }
                    if (rep.modality == Modality.ABSTRACT && ofAny == null) {
                        if (f.returnType.isUnit()) {
                            +run
                        } else +irReturn(res())
                    } else {
                        +irIfThen(
                            b.unitType,
                            irCall(rt("overdubHas")).also {
                                it.arguments[0] = hh()
                                it.arguments[1] = irMember(id)
                            },
                            if (f.returnType.isUnit())
                                irBlock {
                                    +run
                                    +irReturn(irUnit())
                                }
                            else irReturn(res()),
                        )
                        // Kotlin 2.5 compiles `super.size` to an endless recursion if a
                        // Kotlin class is between this one and the Java collection.
                        val getter =
                            if (
                                jvm &&
                                    root?.isJavaClass() == false &&
                                    prop != null &&
                                    rep.isJavaCollectionMember()
                            )
                                getterOf(root, prop.name.asString(), f.returnType)
                            else null
                        val ofMap = rep.takeIf { it.parentAsClass in maps }
                        val up =
                            getter
                                ?: ofAny
                                ?: ofMap
                                ?: over.firstOrNull { o ->
                                    (o.parentAsClass === root || o.parentAsClass in info.second) &&
                                        (o === rep || o.real() === rep)
                                }
                                ?: like.takeIf {
                                    it.parentAsClass === root && it.modality != Modality.ABSTRACT
                                }
                                ?: rep // super call through the direct supertype
                        val x = irCall(up.symbol, f.returnType) as IrCall
                        x.superQualifierSymbol = up.parentAsClass.symbol
                        for (i in rep.typeParameters.indices) x.typeArguments[i] =
                            bound(rep.typeParameters[i])
                        for (i in f.parameters.indices) x.arguments[i] = irGet(f.parameters[i])
                        if (f.returnType.isUnit()) +x else +irReturn(x)
                    }
                }
        }
        c.addFakeOverrides(IrTypeSystemContextImpl(b))
        // This also adds the fields of a Java class. The class would get new ones with the same
        // names, which stay empty.
        c.declarations.removeAll { it is IrProperty && it.isFakeOverride && it.getter == null }
        return c
    }

    /**
     * The number of a member of bridge classes. An update has to tell those of two modules apart.
     */
    private fun IrBuilderWithScope.irMember(id: Int): IrExpression =
        if (part == null) irInt(id)
        else
            irCall(rt("overdubId")).also {
                it.arguments[0] = irGetObject(part.symbol)
                it.arguments[1] = irInt(id)
            }

    /** What Kotlin generates for a [property] in a [c] that inherits it from a Java collection. */
    private fun getterOf(c: IrClass, property: String, type: IrType): IrSimpleFunction =
        ctx.irFactory
            .buildFun {
                name = Name.identifier("get" + property.replaceFirstChar(Char::uppercase))
                returnType = type
            }
            .also {
                it.parent = c
                it.parameters = listOf(it.createDispatchReceiverParameterWithClassParent())
            }

    private fun isOfApp(d: IrDeclaration) = g.isApp(d) || g.isOther(d)

    private fun memKey(f: IrSimpleFunction) =
        f.name.asString() +
            f.parameters.drop(1).joinToString(",", "(", ")") {
                ((erase(it.type) as? IrSimpleType)?.classifier as? IrClassSymbol)
                    ?.owner
                    ?.name
                    ?.asString() ?: "?"
            }

    // ---- dispatch
    /** The groups of [SLOTS] entry points that are next to the functions of a file. */
    val inFiles = HashMap<Int, IrFile>()

    /** @param uses the host objects of the other modules that this one is compiled against */
    fun generate(
        ns: Collection<Native>,
        host: IrClass,
        nFns: Int,
        uses: List<IrClass> = emptyList(),
    ) {
        this.nFns = nFns
        // A dispatcher is a top-level function, and calling one runs the initializers of its file.
        // For classes in a file with initializers that would be too early, so those go into a
        // helper object. So do those of JVM files without top-level functions and properties: such
        // files have no class of their own, and the new one could clash with a file of the same
        // name in another source set.
        val noFacade = HashMap<IrFile, Boolean>()
        fun inHolder(n: Native) =
            n.file != null &&
                n.kind != "touch" &&
                !((n.target is IrFunction || n.target is IrField) &&
                    (n.target as IrDeclaration).parent is IrFile) &&
                (n.file.hasInit() ||
                    jvm &&
                        noFacade.getOrPut(n.file) {
                            n.file.declarations.none { it is IrFunction || it is IrProperty }
                        })
        val groups = ns.groupBy { Triple(it.file ?: hostFile, it.suspend, inHolder(it)) }
        // All of them, because a super call can be in another file. If one fails, see below.
        for ((k, l) in groups) for (n in l) if (n.kind == "bridge")
            runCatching { bridgeFor(n, k.first) }
        val parts = ArrayList<Pair<Int, IrSimpleFunction>>()
        var hostParts = 0
        val hostHolders = HashMap<Int, IrClass>()
        for ((k, l) in
            groups.entries.sortedWith(
                compareBy<Map.Entry<Triple<IrFile, Boolean, Boolean>, *>, IrFile>(FILE_ORDER) {
                        it.key.first
                    }
                    .thenBy { it.key.second }
                    .thenBy { it.key.third }
            )) {
            val (file, susp, inObj) = k
            val rest = ArrayDeque(l.sortedBy { it.key })
            while (rest.isNotEmpty()) {
                val gn = parts.size
                // one JVM class has room for about 30,000 of these calls
                val holder =
                    if (inObj) holder(file, "OverdubH$gn$tag")
                    else if (jvm && file === hostFile)
                        hostHolders.getOrPut(hostParts++ / 128) { holder(file, "OverdubH$gn$tag") }
                    else null
                if (holder == null) inFiles[gn] = file
                val f = dispatcher("overdub\$t$gn$tag", susp, holder ?: file)
                val (id, o, p, bs) = f.parameters.takeLast(4)
                val env = Env(o, p, bs)
                val bl = DeclarationIrBuilder(ctx, f.symbol)
                val brs = ArrayList<IrBranch>()
                var size = 0
                while (rest.isNotEmpty() && brs.size < SLOTS && size < DISPATCHER_SIZE) {
                    val n = rest.removeFirst()
                    val e =
                        try {
                            bl.emit(n, env, file)
                        } catch (t: Unsupported) {
                            failed[n.key] = t.message ?: "?"
                            continue
                        } catch (t: Exception) {
                            failed[n.key] = t.toString() + " " + t.stackTrace.take(3)
                            continue
                        }
                    ids[n.key] = gn * SLOTS + brs.size
                    size += codeSize(e)
                    brs.add(
                        bl.irBranch(
                            bl.irEquals(bl.irGet(id), bl.irInt(brs.size)),
                            if (susp)
                                bl.irBlock(resultType = b.unitType) {
                                    +irReturnTo(
                                        f,
                                        if (e.type.isUnit())
                                            irBlock(resultType = b.anyNType) {
                                                +e
                                                +irUnit()
                                            }
                                        else e,
                                    )
                                }
                            else bl.irBlock(resultType = b.unitType) { +e },
                        )
                    )
                }
                f.body = bl.irBlockBody {
                    +IrWhenImpl(-1, -1, b.unitType, IrStatementOrigin.WHEN, brs)
                    if (susp) +irReturn(irNull())
                }
                parts.add(gn to f)
            }
        }
        val others = host.takeIf { uses.isNotEmpty() && part == null }
        for (susp in listOf(false, true)) {
            val f = host.functions.single { it.name.asString() == if (susp) "callS" else "call" }
            val mine = parts.filter { it.second.isSuspend == susp }
            // Two levels, so that this also stays a small jump table in a large app.
            if (mine.size <= SLOTS) dispatch(f, SLOT_BITS, mine, others)
            else {
                val holder = holder(hostFile, (if (susp) "OverdubCallS" else "OverdubCall") + tag)
                dispatch(
                    f,
                    2 * SLOT_BITS,
                    mine
                        .groupBy { it.first / SLOTS }
                        .map { (n, group) ->
                            n to
                                dispatcher("overdub\$g$n", susp, holder).also {
                                    dispatch(it, SLOT_BITS, group)
                                }
                        },
                    others,
                )
            }
        }
        getter(host, "nFns") { irInt(nFns) }
        if (part != null) getter(host, "part") { irString(g.others.name) }
        if (uses.isNotEmpty())
            getter(host, "uses") {
                irCall(rt("overdubHosts")).also { c ->
                    val type = rt("overdubHosts").owner.parameters[0].varargElementType!!
                    c.arguments[0] = irVararg(type, uses.map { irGetObject(it.symbol) })
                }
            }
    }

    /** Tells the app the ID of its build. This comes last, see `Manifest.idOf`. */
    fun writeId(host: IrClass, id: String) = getter(host, "hostId") { irString(id) }

    fun writeInventory(host: IrClass, inventory: String) =
        getter(host, "inventory") {
            val join = rt("overdubInventory")
            irCall(join).also { call ->
                call.arguments[0] =
                    irVararg(
                        join.owner.parameters[0].varargElementType!!,
                        inventory.chunked(32_000).map { irString(it) },
                    )
            }
        }

    private fun getter(host: IrClass, n: String, v: IrBuilderWithScope.() -> IrExpression) {
        val f =
            host.declarations
                .filterIsInstance<IrProperty>()
                .singleOrNull { it.name.asString() == n && !it.isFakeOverride }
                ?.getter ?: error("the host object has no '$n'")
        f.body = DeclarationIrBuilder(ctx, f.symbol).irBlockBody { +irReturn(v()) }
    }

    private fun dispatcher(
        n: String,
        susp: Boolean,
        parent: IrDeclarationContainer,
    ): IrSimpleFunction {
        val f =
            ctx.irFactory.buildFun {
                name = Name.identifier(n)
                returnType = if (susp) b.anyNType else b.unitType
                visibility = DescriptorVisibilities.PUBLIC
                isSuspend = susp
            }
        f.parent = parent
        if (parent is IrClass)
            f.parameters = listOf(f.createDispatchReceiverParameterWithClassParent())
        f.addValueParameter("id", b.intType)
        f.addValueParameter("o", arrT)
        f.addValueParameter("p", lngT)
        f.addValueParameter("b", b.intType)
        parent.declarations.add(f)
        return f
    }

    /**
     * Lets [f] call the function in [to] whose number is `id shr shift`.
     *
     * @param others the host object if other numbers belong to other modules of the app
     */
    private fun dispatch(
        f: IrSimpleFunction,
        shift: Int,
        to: List<Pair<Int, IrSimpleFunction>>,
        others: IrClass? = null,
    ) {
        val ps = f.parameters.takeLast(4)
        fun IrBuilderWithScope.op(n: String, x: IrExpression, y: Int) =
            irCallOp(
                b.intClass.owner.functions.single { it.name.asString() == n }.symbol,
                b.intType,
                x,
                irInt(y),
            )
        f.body =
            DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                // compared as a variable: the JVM compiler makes a jump table only from that
                val group = irTemporary(op("shr", irGet(ps[0]), shift))
                val brs = to.map { (n, t) ->
                    val c = irCall(t.symbol)
                    val args =
                        listOf(
                            if (shift == SLOT_BITS) op("and", irGet(ps[0]), SLOTS - 1)
                            else irGet(ps[0])
                        ) + ps.drop(1).map { irGet(it) }
                    val self = (t.parent as? IrClass)?.let { irGetObject(it.symbol) }
                    (listOfNotNull(self) + args).forEachIndexed { i, a -> c.arguments[i] = a }
                    irBranch(irEquals(irGet(group), irInt(n)), if (f.isSuspend) irReturn(c) else c)
                }
                val rest = others?.let {
                    val c = irCall(rt(if (f.isSuspend) "overdubPartS" else "overdubPart"))
                    c.arguments[0] = irGetObject(it.symbol)
                    ps.forEachIndexed { i, p -> c.arguments[i + 1] = irGet(p) }
                    irElseBranch(if (f.isSuspend) irReturn(c) else c)
                }
                val all = brs + listOfNotNull(rest)
                if (all.isNotEmpty()) +IrWhenImpl(-1, -1, b.unitType, IrStatementOrigin.WHEN, all)
                if (f.isSuspend) +irReturn(irNull())
            }
    }

    /** About how many bytes of JVM code [e] becomes. */
    private fun codeSize(e: IrExpression): Int {
        var n = 0
        e.accept(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    n += 3
                    element.acceptChildrenVoid(this)
                }

                override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                    // The explicit !! replaces the check inside the JVM cast. Count it once so
                    // the smaller cast does not split a dispatcher or renumber its entries.
                    if (jvm && expression.symbol == b.checkNotNullSymbol) {
                        expression.acceptChildrenVoid(this)
                        return
                    }
                    // also what a left out argument takes
                    n += 2 * expression.arguments.count { it == null }
                    if (expression.symbol.owner.let { it.isInline && it.body == null }) n += INLINED
                    super.visitFunctionAccess(expression)
                }
            },
            null,
        )
        return n
    }

    private fun holder(file: IrFile, n: String): IrClass {
        val c =
            ctx.irFactory.buildClass {
                name = Name.identifier(n)
                kind = ClassKind.OBJECT
                modality = Modality.FINAL
                visibility = DescriptorVisibilities.PUBLIC
            }
        c.parent = file
        file.declarations.add(c)
        c.createThisReceiverParameter()
        c.superTypes = listOf(b.anyType)
        val ct = c.addConstructor {
            isPrimary = true
            returnType = c.defaultType
            visibility = DescriptorVisibilities.PRIVATE
        }
        ct.body =
            DeclarationIrBuilder(ctx, ct.symbol).irBlockBody {
                +irDelegatingConstructorCall(b.anyClass.owner.constructors.single())
                +IrInstanceInitializerCallImpl(-1, -1, c.symbol, b.unitType)
            }
        return c
    }

    private fun IrBuilderWithScope.irReturnTo(f: IrSimpleFunction, v: IrExpression) =
        IrReturnImpl(-1, -1, b.nothingType, f.symbol, v)
}

/** The start of the names of bridge classes without a base class. */
private const val ONLY_INTERFACES = "bridge:|"

private val ENTRY = setOf("kotlin.Comparable", "java.io.Serializable")

/**
 * Cast without two extra checks of the JVM. Function arity: composable lambda objects implement
 * every arity but report 2. Mutable collections: Java code may pass Kotlin's read-only ones where a
 * signature says mutable.
 */
fun IrBuilderWithScope.castTo(e: IrExpression, t: IrType): IrExpression =
    if (t.needsImplicitCast()) irImplicitCast(e, t) else irAs(e, t)

private fun IrType.needsImplicitCast() =
    isFunction() ||
        isSuspendFunction() ||
        isKFunction() ||
        isKSuspendFunction() ||
        classFqName?.asString()?.startsWith("kotlin.collections.Mutable") == true
