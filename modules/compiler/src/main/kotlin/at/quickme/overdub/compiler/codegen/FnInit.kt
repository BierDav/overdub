// Constructors and what a class does before its first use.
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.compiler.parts.Version
import at.quickme.overdub.op.Op
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

// ---- constructors of patch classes: fn(this, params...) returns this
fun Gen.ctorFn(c: IrConstructor, ts: Map<IrTypeParameterSymbol, IrType>, inst: Any): GFn {
    if (isOther(c)) return otherCtor(c)
    val local = c.parentAsClass.isInsideCode() && ts.isNotEmpty()
    return methodFns.getOrPut(if (local) inst to c else c) {
        val g = GFn(Keys.fn(c), listOf(0) + c.parameters.map { kindOf(it.type) }, 0, false)
        if (!c.parentAsClass.isInsideCode()) analyze(c.parentAsClass, c.parentAsClass)
        val k = cls(c.parentAsClass, if (local) ts else emptyMap(), inst)
        gen(g) { FnGen(this, g, c, null, k, if (local) ts else emptyMap(), inst).ctor(c) }
        g
    }
}

fun FnGen.ctor(c: IrConstructor) {
    val k = c.parentAsClass
    ctorOf = k
    thisReg = tmp()
    vars[k.thisReceiver!!.symbol] = Loc(thisReg, 0, false)
    for (p in c.parameters) bindParam(p.symbol, kindOf(p.type))
    start()
    withNlr {
        for (s in (c.body as? IrBlockBody)?.statements.orEmpty()) {
            val m = top
            when {
                s is IrDelegatingConstructorCall -> delegating(s, k)
                s is IrEnumConstructorCall -> delegating(s, k)
                s is IrInstanceInitializerCall -> {
                    for (d in k.declarations) when (d) {
                        is IrProperty -> d.backingField?.let { fieldInit(it, k) }
                        is IrField -> fieldInit(d, k)
                        is IrAnonymousInitializer -> for (x in d.body.statements) stmt(x)
                        else -> {}
                    }
                }
                else -> stmt(s)
            }
            if (s !is IrVariable) top = m
        }
        emit(Op.RTO, thisReg)
    }
    finish()
}

/** Calls [fn] with the parameters of this function and returns its result. */
fun FnGen.pass(fn: IrSimpleFunction) {
    val (v, k) =
        invoke(fn, List(fn.typeParameters.size) { null }, null, null) { i, dst, to ->
            conv(i, f.pk[i], dst, to)
            true
        }
    val r = tmp()
    conv(v, k, r, f.ret)
    emit(if (f.ret == 0) Op.RTO else Op.RTP, r)
}

/** Calls [v], which an installed class has as its version of the new member [fn]. */
fun FnGen.version(fn: IrSimpleFunction, v: IrSimpleFunction) {
    val pk = f.pk
    for (i in pk) tmp()
    if (!g.isNewMember(v)) pass(v)
    else {
        val b = alloc(pk.size)
        for (i in pk.indices) conv(i, pk[i], b + i, kindOf(v.parameters[i].type))
        op(if (fn.isSuspend) Op.CALIS else Op.CALI, 'I', g.function(v), b)
        conv(b, if (v.isSuspend) 0 else kindOf(v.returnType), b, f.ret)
        emit(if (f.ret == 0) Op.RTO else Op.RTP, b)
    }
    finish()
}

/**
 * Finds the version of a new member for an object: objects of the update have a table, for those of
 * the app one version after the other is asked.
 */
internal fun FnGen.virtual(call: GFn, versions: List<Version>) {
    val pk = f.pk
    for (i in pk) tmp()
    val b = alloc(pk.size)
    fun ret() = emit(if (f.ret == 0) Op.RTO else Op.RTP, b)
    val t = tmp()
    emit(Op.MOVO, t, 0)
    native(rtn("ofPatch"), t)
    val native = Label()
    jmp(native, Op.JZ, t)
    for (i in pk.indices) conv(i, pk[i], b + i, pk[i])
    val p = f.n
    f.add(if (f.suspend) Op.CALVS else Op.CALV)
    fix('K', call.ext!!.member, p)
    f.add(b)
    f.add(pk.size)
    ret()
    mark(native)
    for (v in versions) {
        val next = Label()
        if (v.cls != null) {
            emit(Op.MOVO, t, 0)
            native(Native("is:" + v.cls, null, "is", null), t)
            jmp(next, Op.JZ, t)
        }
        for (i in pk.indices) conv(i, pk[i], b + i, pk[i])
        op(if (f.suspend) Op.CALIS else Op.CALI, 'I', v.code, b)
        ret()
        mark(next)
    }
    emitErr(4, "an object of native code has no ${call.ext!!.member.substringBefore('(')}")
    finish()
}

// ---- constructors of native classes
/** Creates an object of [c] and calls only the constructor [sup] of its base class. */
fun created(c: IrClass, sup: IrConstructor, mask: Long) =
    Native(
        "raw:" + Keys.cls(c) + "#" + Keys.fn(sup) + if (mask == 0L) "" else "-" + mask.toString(16),
        c.outerFile(),
        "raw",
        c,
        mask,
        extra = sup,
    )

/** What creates the object for this constructor; null if another constructor of its class does. */
fun IrConstructor.creation(isApp: (IrDeclaration) -> Boolean): Native? {
    val d = delegation() ?: return null
    val sup = d.symbol.owner
    if (sup.parent === parent) return null
    // default values of the app are evaluated in the patch, those of libraries in the library
    var mask = 0L
    if (!isApp(sup))
        for (i in sup.parameters.indices) if (d.arguments[i] == null) mask = mask or (1L shl i)
    return created(parentAsClass, sup, mask)
}

fun FnGen.ctorInit(c: IrConstructor) {
    val k = c.parentAsClass
    initClass = k
    thisReg = tmp()
    vars[k.thisReceiver!!.symbol] = Loc(thisReg, 0, false)
    for (p in c.parameters) bindParam(p.symbol, kindOf(p.type))
    start()
    withNlr {
        for (s in (c.body as IrBlockBody).statements) {
            val m = top
            when (s) {
                is IrDelegatingConstructorCall ->
                    g.extended[k]
                        ?.takeIf { it.added.isNotEmpty() && s.symbol.owner.parent !== k }
                        ?.let {
                            val b = alloc(2)
                            emit(Op.MOVO, b, thisReg)
                            emit2(Op.NEW, b + 1, 'C', g.addedCls(it))
                            native(Native("sx:" + Keys.cls(k), k.outerFile(), "sx", k), b)
                        }
                is IrInstanceInitializerCall ->
                    for (d in k.declarations) when (d) {
                        is IrProperty -> d.backingField?.let { nativeFieldInit(it) }
                        is IrField -> nativeFieldInit(d)
                        is IrAnonymousInitializer -> for (x in d.body.statements) stmt(x)
                        else -> {}
                    }
                else -> stmt(s)
            }
            if (s !is IrVariable) top = m
        }
        emit(Op.RTU)
    }
    finish()
}

private fun FnGen.nativeFieldInit(fl: IrField) {
    val i = fl.initializer?.expression ?: return
    if (fl.isEmptyAtFirst(native = g.added(fl) == null)) return
    if (fl.isStatic || fl.correspondingPropertySymbol?.owner?.isConst == true) return
    noRealEnumIn(fl, i)
    val k = kindOf(fl.type)
    val b = alloc(2)
    emit(Op.MOVO, b, thisReg)
    evTo(i, b + 1, k)
    val x = g.added(fl)
    if (x != null) setAdded(b, x, fl, b + 1)
    else native(Native("sf:" + Keys.fld(fl), fl.outerFile(), "sf", fl), b)
}

/** Creates an object of a class that exists only in the update, for code of other modules. */
fun FnGen.make(c: IrConstructor) {
    val ps = c.parameters.map { bindParam(it.symbol, kindOf(it.type)) }
    start()
    val o =
        newObjA(c.parentAsClass, c) { i, dst, k ->
            conv(ps[i], kindOf(c.parameters[i].type), dst, k)
            true
        }
    emit(Op.RTO, o)
    finish()
}

fun FnGen.create(c: IrConstructor) {
    val k = c.parentAsClass
    initClass = k
    val ps = c.parameters.map { bindParam(it.symbol, kindOf(it.type)) }
    start()
    thisReg = tmp()
    vars[k.thisReceiver!!.symbol] = Loc(thisReg, 0, false)
    withNlr {
        val s = c.delegation() ?: no("${k.name} has a constructor without a super call")
        val t = s.symbol.owner
        noRealEnum(t, s.typeArguments.toList()) { s.arguments[it] }
        val arg = { i: Int, dst: Int, kk: Int ->
            s.arguments[i]?.let { evTo(it, dst, kk) } != null
        }
        val o =
            if (t.parent === k) invoke(t, emptyList(), null, null, arg).first
            else {
                val b = alloc(maxOf(1, t.parameters.size))
                val types = given(t, s.typeArguments.toList()) { s.arguments[it] }
                val mask = args(t, b, types, arg)
                compact(t.parameters, mask, b)
                native(created(k, t, mask), b)
                b
            }
        emit(Op.MOVO, thisReg, o)
        val b = alloc(ps.size + 1)
        emit(Op.MOVO, b, thisReg)
        for ((i, p) in c.parameters.withIndex()) kindOf(p.type).let {
            conv(ps[i], it, b + 1 + i, it)
        }
        op(Op.CALI, 'I', g.ctorInit(c), b)
        emit(Op.RTO, thisReg)
    }
    finish()
}

private fun FnGen.fieldInit(fl: IrField, k: IrClass) {
    val i = fl.initializer?.expression ?: return
    if (fl.isEmptyAtFirst(native = false)) return
    noRealEnumIn(fl, i)
    val t = tmp()
    val kk = kindOf(fl.type)
    evTo(i, t, kk)
    write(fl, thisReg, g.cls(k, curT, curInst).fieldIdx[fl.symbol]!!, t)
}

private fun FnGen.delegating(s: IrFunctionAccessExpression, k: IrClass) {
    val t = s.symbol.owner as IrConstructor
    val tc = t.parentAsClass
    val gc = g.cls(k, curT, curInst)
    if (tc.isAny() || tc.kotlinFqName.asString() == "kotlin.Enum") {
        // nothing to call
    } else if (g.isInterp(tc)) {
        // its type parameters can stand for any class: the code is in the update as well
        noRealEnumGiven(t, s.typeArguments.toList()) { s.arguments.getOrNull(it) }
        callCtorOn(thisReg, t) { s.arguments.getOrNull(it) }
    } else {
        val ps = t.parameters
        noRealEnum(t, s.typeArguments.toList()) { s.arguments[it] }
        val b = alloc(ps.size + 1)
        emit(Op.MOVO, b, thisReg)
        val mask =
            args(t, b + 1, given(t, s.typeArguments.toList()) { s.arguments[it] }) { i, dst, kk ->
                val a = s.arguments[i]
                if (a != null) {
                    evTo(a, dst, kk)
                    true
                } else false
            }
        if (mask != 0L) {
            compact(ps, mask, b + 1)
        }
        val info = g.bridgeInfo[gc.nativeBridge!!]!!
        native(
            Native(
                gc.nativeBridge!! + "#" + Keys.fn(t) + mk(mask),
                appFileOf(info),
                "bridge",
                t,
                mask,
                extra = info,
                owner = gc.bridgeOwner,
            ),
            b,
        )
        emit(Op.MOVO, thisReg, b)
    }
    if (k.kind == ClassKind.OBJECT && !k.isInsideCode()) fix1(Op.SST, 'V', g.objStatic(k), thisReg)
}
