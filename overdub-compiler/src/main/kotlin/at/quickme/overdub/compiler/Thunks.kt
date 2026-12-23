@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler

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
import org.jetbrains.kotlin.name.*

/** Generates the direct native calls (thunks) and the bridge classes into the app module. */
class Thunks(val ctx: IrPluginContext, val g: Gen, val hostFile: IrFile, val jvm: Boolean) {
    val b = ctx.irBuiltIns

    fun rt(n: String) =
        ctx.referenceFunctions(CallableId(FqName("at.quickme.overdub"), Name.identifier(n)))
            .single()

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
    private val arrT = b.arrayClass.typeWith(b.anyNType)
    private val lngT = b.longArray.owner.defaultType
    val failed = LinkedHashMap<String, String>()
    val chunk = 128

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
        else if ((jvm && !isFunT(et)) || isVal(et)) irAs(c, et) else irImplicitCast(c, et)
    }

    private fun isFunT(t: IrType) =
        t.isFunction() || t.isKFunction() || t.isSuspendFunction() || t.isKSuspendFunction()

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
                    castTo(x, t)
                } else read(e, j, t)
            j++
        }
    }

    private fun IrBuilderWithScope.readT(e: Env, j: Int, t: IrType): IrExpression {
        val c = irCall(rd[0])
        c.arguments[0] = irGet(e.o)
        c.arguments[1] = at(e, j)
        return if (t.isNullableAny()) c else castTo(c, t)
    }

    private fun IrBuilderWithScope.emit(n: Native, e: Env, file: IrFile): IrExpression =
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
                        (n.target as IrClass).symbol.starProjectedType,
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
                if (jvm) f.isFinal = false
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
                val br = bridge(n, file)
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
            "superA" -> {
                val c = n.extra as IrClass
                val fn = n.target as IrSimpleFunction
                val m = superFn(c, fn, n.sup!!)
                val x = irCall(m.symbol)
                for (i in m.parameters.indices) x.arguments[i] = read(e, i, m.parameters[i].type)
                write(e, fn.returnType, x)
            }
            "superB" -> {
                val br =
                    bridges.entries.firstOrNull { it.key.substringBefore('#') == n.extra }?.value
                        ?: no("bridge missing for super call")
                val fn = n.target as IrSimpleFunction
                val m = superFn(br, fn, n.sup!!)
                val x = irCall(m.symbol)
                for (i in m.parameters.indices) x.arguments[i] = read(e, i, m.parameters[i].type)
                write(e, fn.returnType, x)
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

    private fun wide(f: IrField) {
        if (jvm && f.visibility == DescriptorVisibilities.PRIVATE) {
            f.visibility = DescriptorVisibilities.PUBLIC
            if (!wideNames.add(Keys.parent(f) + f.name))
                f.name = Name.identifier(f.name.asString() + "\$x" + wideNames.size)
        }
    }

    private val outers = HashMap<IrClass, IrSimpleFunction>()

    private fun outerFn(c: IrClass) =
        outers.getOrPut(c) {
            val o = c.parentAsClass
            val f =
                c.addFunction(
                    "overdub\$outer${outers.size}",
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
    private val supers = HashMap<Pair<IrClass, IrSimpleFunction>, IrSimpleFunction>()

    private fun superFn(c: IrClass, fn: IrSimpleFunction, sup: IrClassSymbol) =
        supers.getOrPut(c to fn) {
            val f =
                c.addFunction(
                    "overdub\$super${sn++}",
                    erase(fn.returnType),
                    Modality.FINAL,
                    DescriptorVisibilities.PUBLIC,
                )
            for (p in fn.parameters.drop(1)) f.addValueParameter(
                p.name.asString().filter { it.isLetterOrDigit() }.ifEmpty { "p" },
                erase(p.type),
            )
            f.body =
                DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                    val x =
                        irCall(
                            (sup.owner.functions.firstOrNull { it.real() === fn } ?: fn).symbol,
                            erase(fn.returnType),
                        )
                    (x as IrCall).superQualifierSymbol = sup
                    for (i in fn.typeParameters.indices) x.typeArguments[i] =
                        bound(fn.typeParameters[i])
                    for (i in f.parameters.indices) x.arguments[i] = irGet(f.parameters[i])
                    +irReturn(x)
                }
            f
        }

    // ---- bridge classes: native subclass whose methods run bytecode
    val bridges = LinkedHashMap<String, IrClass>()

    private fun objc(c: IrClass): Boolean =
        c.kotlinFqName.asString() == "kotlinx.cinterop.ObjCObject" ||
            c.superTypes.any { t -> t.classOrNull?.owner?.let { objc(it) } == true }

    private fun bridge(n: Native, file: IrFile): IrClass =
        bridges.getOrPut(n.key) {
            @Suppress("UNCHECKED_CAST") val info = n.extra as Pair<IrClass?, List<IrClass>>
            val sc = n.target as IrConstructor?
            val root = info.first
            if (!jvm && (listOfNotNull(root) + info.second).any { objc(it) })
                no(
                    "bridge for an Objective-C class or protocol"
                ) // a Kotlin/Native class cannot have Kotlin and Objective-C supertypes (from
                  // verify-realapp)
            val c =
                ctx.irFactory.buildClass {
                    name = Name.identifier("OverdubBridge${bridges.size}")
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
            if (root != null && root.modality == Modality.SEALED) root.sealedSubclasses += c.symbol
            for (i in info.second) if (i.modality == Modality.SEALED) i.sealedSubclasses += c.symbol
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
            c.addFunction("overdubH", ioType, Modality.FINAL, DescriptorVisibilities.PUBLIC).also {
                f ->
                f.overriddenSymbols = listOf(oh.symbol)
                f.body =
                    DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                        +irReturn(irGetField(irGet(f.dispatchReceiverParameter!!), h))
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
            val sigs = LinkedHashMap<String, ArrayList<IrSimpleFunction>>()
            for ((_, l) in groups) {
                val r = l[0]
                sigs
                    .getOrPut(
                        r.name.asString() +
                            r.parameters.drop(1).joinToString { Keys.ty(erase(it.type)) } +
                            r.isSuspend
                    ) {
                        ArrayList()
                    }
                    .addAll(l)
            }
            // members the direct supertypes only inherit: they must count as overridden too,
            // otherwise the class gets the same method a second time
            val inherited =
                (listOfNotNull(root) + info.second)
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
            for ((_, fs) in sigs) {
                val rep = fs[0]
                if (rep.modality == Modality.FINAL) continue
                val over =
                    (fs + inherited.filter { x -> x.allOverridden().any { it in fs } }).distinct()
                val vis = rep.visibility
                if (
                    vis != DescriptorVisibilities.PUBLIC &&
                        vis != DescriptorVisibilities.PROTECTED &&
                        !g.isApp(rep)
                ) {
                    if (rep.modality == Modality.ABSTRACT)
                        no("abstract internal member ${rep.name}")
                    continue
                }
                val key = "bm:" + Keys.fn(rep)
                val id = bmIds.getOrPut(key) { bmIds.size }
                for (f in fs) bmIds.getOrPut("bm:" + Keys.fn(f)) { id }
                val prop = rep.correspondingPropertySymbol?.owner
                val f =
                    if (prop == null)
                        c.addFunction {
                            name = rep.name
                            returnType = erase(rep.returnType)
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
                                returnType = erase(rep.returnType)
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
                f.parameters =
                    listOf(f.createDispatchReceiverParameterWithClassParent()) +
                        rep.parameters.drop(1).map { p ->
                            p.copyTo(
                                f,
                                type = erase(p.type),
                                defaultValue = null,
                                varargElementType = p.varargElementType?.let { erase(it) },
                            )
                        }
                f.overriddenSymbols = over.map { it.symbol }
                f.body =
                    DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                        fun hh() = irGetField(irGet(f.parameters[0]), h)
                        val run =
                            irCall(rt(if (f.isSuspend) "overdubBridgeS" else "overdubBridge"))
                                .also {
                                    it.arguments[0] = hh()
                                    it.arguments[1] = irInt(id)
                                    it.arguments[2] =
                                        irVararg(b.anyNType, f.parameters.map { p -> irGet(p) })
                                }
                        fun res() = if (f.returnType.isUnit()) run else castTo(run, f.returnType)
                        if (rep.modality == Modality.ABSTRACT) {
                            if (f.returnType.isUnit()) {
                                +run
                            } else +irReturn(res())
                        } else {
                            +irIfThen(
                                b.unitType,
                                irCall(rt("overdubHas")).also {
                                    it.arguments[0] = hh()
                                    it.arguments[1] = irInt(id)
                                },
                                if (f.returnType.isUnit())
                                    irBlock {
                                        +run
                                        +irReturn(irUnit())
                                    }
                                else irReturn(res()),
                            )
                            val up =
                                over.firstOrNull { o ->
                                    (o.parentAsClass === root || o.parentAsClass in info.second) &&
                                        (o === rep || o.real() === rep)
                                } ?: rep // super call through the direct supertype
                            val x = irCall(up.symbol, f.returnType) as IrCall
                            x.superQualifierSymbol = up.parentAsClass.symbol
                            for (i in rep.typeParameters.indices) x.typeArguments[i] =
                                bound(rep.typeParameters[i])
                            for (i in f.parameters.indices) x.arguments[i] = irGet(f.parameters[i])
                            if (f.returnType.isUnit()) +x else +irReturn(x)
                        }
                    }
            }
            try {
                c.addFakeOverrides(IrTypeSystemContextImpl(b))
            } catch (t: Throwable) {
                throw t
            }
            c
        }

    private fun memKey(f: IrSimpleFunction) =
        f.name.asString() +
            f.parameters.drop(1).joinToString(",") {
                ((erase(it.type) as? IrSimpleType)?.classifier as? IrClassSymbol)
                    ?.owner
                    ?.name
                    ?.asString() ?: "?"
            }

    // ---- dispatch
    fun generate(ns: Collection<Native>, host: IrClass, hostId: () -> String, nFns: Int) {
        // A dispatcher is a top-level function, and calling one runs the initializers of its file.
        // For classes in a file with initializers that would be too early, so those go into a
        // helper object.
        fun inHolder(n: Native) =
            n.file != null &&
                n.kind != "touch" &&
                !((n.target is IrFunction || n.target is IrField) &&
                    (n.target as IrDeclaration).parent is IrFile) &&
                n.file.hasInit()
        val groups = ns.groupBy { Triple(it.file ?: hostFile, it.suspend, inHolder(it)) }
        val parts = ArrayList<Triple<Int, IrSimpleFunction, Boolean>>()
        var gi = 0
        for ((k, l) in
            groups.entries.sortedBy {
                it.key.first.fileEntry.name + it.key.second + it.key.third
            }) for (part in l.sortedBy { it.key }.chunked(chunk)) {
            val (file, susp, inObj) = k
            val gn = gi++
            val holder = if (inObj) holder(file, gn) else null
            val f =
                ctx.irFactory.buildFun {
                    name = Name.identifier("overdub\$t$gn")
                    returnType = if (susp) b.anyNType else b.unitType
                    visibility = DescriptorVisibilities.PUBLIC
                    isSuspend = susp
                }
            f.parent = holder ?: file
            if (holder != null)
                f.parameters = listOf(f.createDispatchReceiverParameterWithClassParent())
            val id = f.addValueParameter("id", b.intType)
            val o = f.addValueParameter("o", arrT)
            val p = f.addValueParameter("p", lngT)
            val bs = f.addValueParameter("b", b.intType)
            val env = Env(o, p, bs)
            val bl = DeclarationIrBuilder(ctx, f.symbol)
            val brs = ArrayList<IrBranch>()
            for ((i, n) in part.withIndex()) {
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
                ids[n.key] = gn * chunk + i
                brs.add(
                    bl.irBranch(
                        bl.irEquals(bl.irGet(id), bl.irInt(i)),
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
            (holder?.declarations ?: file.declarations).add(f)
            parts.add(Triple(gn, f, susp))
        }
        for (susp in listOf(false, true)) {
            val f = host.functions.single { it.name.asString() == if (susp) "callS" else "call" }
            val (_, id, o, p, bs) = f.parameters
            f.body =
                DeclarationIrBuilder(ctx, f.symbol).irBlockBody {
                    val brs =
                        parts
                            .filter { it.third == susp }
                            .map { (gn, t, _) ->
                                val c =
                                    irCall(t.symbol).also {
                                        val z =
                                            (t.parent as? IrClass)?.let { h ->
                                                it.arguments[0] = irGetObject(h.symbol)
                                                1
                                            } ?: 0
                                        it.arguments[z] =
                                            irCallOp(
                                                b.intClass.owner.functions
                                                    .single { x -> x.name.asString() == "and" }
                                                    .symbol,
                                                b.intType,
                                                irGet(id),
                                                irInt(chunk - 1),
                                            )
                                        it.arguments[z + 1] = irGet(o)
                                        it.arguments[z + 2] = irGet(p)
                                        it.arguments[z + 3] = irGet(bs)
                                    }
                                irBranch(
                                    irEquals(
                                        irCallOp(
                                            b.intClass.owner.functions
                                                .single { x -> x.name.asString() == "shr" }
                                                .symbol,
                                            b.intType,
                                            irGet(id),
                                            irInt(7),
                                        ),
                                        irInt(gn),
                                    ),
                                    if (susp) irReturn(c) else c,
                                )
                            }
                    if (brs.isNotEmpty())
                        +IrWhenImpl(-1, -1, b.unitType, IrStatementOrigin.WHEN, brs)
                    if (susp) +irReturn(irNull())
                }
        }
        fun getter(n: String, v: IrBuilderWithScope.() -> IrExpression) {
            val f =
                host.declarations
                    .filterIsInstance<IrProperty>()
                    .single { it.name.asString() == n }
                    .getter!!
            f.body = DeclarationIrBuilder(ctx, f.symbol).irBlockBody { +irReturn(v()) }
        }
        getter("hostId") { irString(hostId()) }
        getter("nFns") { irInt(nFns) }
    }

    private fun holder(file: IrFile, n: Int): IrClass {
        val c =
            ctx.irFactory.buildClass {
                name = Name.identifier("OverdubH$n")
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

/**
 * Cast without the JVM's function-arity check: composable lambda objects implement every arity but
 * report 2.
 */
fun IrBuilderWithScope.castTo(e: IrExpression, t: IrType): IrExpression =
    if (t.isFunction() || t.isSuspendFunction() || t.isKFunction() || t.isKSuspendFunction())
        irImplicitCast(e, t)
    else irAs(e, t)
