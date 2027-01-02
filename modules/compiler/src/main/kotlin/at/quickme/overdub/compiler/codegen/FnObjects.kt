// Objects: types, fields, lambdas, references and new objects.
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.op.Op
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.types.isNullable
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

// ---- types
fun FnGen.subst(t: IrType): IrType {
    if (curT.isEmpty() || t !is IrSimpleType) return t
    val c = t.classifier
    if (c is IrTypeParameterSymbol) {
        val s = curT[c] ?: return t
        return if (t.isMarkedNullable()) s.makeNullable() else s
    }
    return if (t.arguments.isEmpty()) t else t.substitute(curT)
}

/**
 * Type of `is`/`as`: a type parameter that is not reified is erased to its bound, also after
 * inlining.
 */
private fun FnGen.opType(t: IrType): IrType =
    if (((t as? IrSimpleType)?.classifier as? IrTypeParameterSymbol)?.owner?.isReified == false) t
    else subst(t)

fun FnGen.isType(r: Int, t0: IrType, d: Int, of: IrType? = null, isCast: Boolean = false) {
    val t = opType(t0) as? IrSimpleType ?: no("dynamic")
    val nul = t.isMarkedNullable()
    val end = Label()
    val c = t.classifier
    if (c is IrTypeParameterSymbol) {
        val b = c.owner.superTypes.firstOrNull()
        if (b == null || (b.isNullableAny())) {
            emit(Op.LDI, d, 1)
            return
        }
        return isType(r, if (t.isMarkedNullable()) b.makeNullable() else b, d, of, isCast)
    }
    if (nul) {
        emit(Op.LDI, d, 1)
        jmp(end, Op.JNUL, r)
    }
    val o = (c as IrClassSymbol).owner
    if (g.isInterp(o)) emit(Op.ISC, d, r).also { fix('C', g.cls(o, emptyMap()), f.n - 3) }
    else if (o.isAny()) {
        val y = Label()
        emit(Op.LDI, d, 1)
        jmp(y, Op.JNN, r)
        emit(Op.LDI, d, 0)
        mark(y)
    } else {
        of?.let { noEnumCheck(o, it) }
        val b = tmp()
        emit(Op.MOVO, b, r)
        val plain = Native("is:" + Keys.cls(o), if (g.isApp(o)) o.outerFile() else null, "is", o)
        native(typedCheck(t, isCast) ?: plain, b)
        emit(Op.MOVP, d, b)
    }
    mark(end)
}

/**
 * `x as? Array<String>`: the JVM looks at the elements, too. The link refuses it if the installed
 * app has no such check. The code is the same then, so that a function without a change stays one.
 *
 * @return null if every array will do. A wrong one gets through a cast, which Kotlin has warned
 *   about
 */
private fun FnGen.typedCheck(t: IrSimpleType, isCast: Boolean): Native? {
    if (!g.jvm || t.classFqName?.asString() != "kotlin.Array") return null
    val name = Keys.element(t.makeNotNull())
    f.types += name
    val of = (t.arguments.single().typeOrNull as? IrSimpleType)?.classifier as? IrClassSymbol
    if (isCast || of == null || name == "kotlin.Array<kotlin.Any>") return null
    return Native("is:$name", of.owner.fileIfApp(), "is", t.makeNotNull())
}

internal fun FnGen.typeOp(e: IrTypeOperatorCall, w: Int): Int {
    val a = e.argument
    val ek = kindOf(e.type)
    when (e.operator) {
        IrTypeOperator.IMPLICIT_CAST,
        IrTypeOperator.IMPLICIT_DYNAMIC_CAST,
        IrTypeOperator.REINTERPRET_CAST,
        IrTypeOperator.IMPLICIT_INTEGER_COERCION -> {
            val ak = kindOf(a.type)
            if (ak == ek) return ev(a, w)
            val t = tmp()
            evTo(a, t, ak)
            val r = d(w)
            if (e.operator == IrTypeOperator.REINTERPRET_CAST && ak == 1 && ek == 5) {
                emit(Op.MOVP, r, t)
                return r
            } // since 2.5.20 Compose reads a Boolean as an Int on the JVM; registers already
            // hold 0 or 1
            conv(t, ak, r, ek)
            return r
        }
        IrTypeOperator.IMPLICIT_NOTNULL -> {
            val t = tmp()
            evTo(a, t, 0)
            emit(Op.NPE, t)
            val r = d(w)
            conv(t, 0, r, ek)
            return r
        }
        IrTypeOperator.IMPLICIT_COERCION_TO_UNIT -> {
            effect(a)
            return d(w).also { emit(Op.UNT, it) }
        }
        IrTypeOperator.INSTANCEOF,
        IrTypeOperator.NOT_INSTANCEOF -> {
            noArrayCheck(opType(e.typeOperand), a.type)
            val t = tmp()
            evTo(a, t, 0)
            val r = tmp()
            isType(t, e.typeOperand, r, a.type)
            if (e.operator == IrTypeOperator.NOT_INSTANCEOF) emit(Op.NOT, r, r)
            return r
        }
        IrTypeOperator.CAST -> {
            val to = opType(e.typeOperand)
            val t = tmp()
            evTo(a, t, 0)
            if (
                (e.typeOperand as? IrSimpleType)?.nullability ==
                    SimpleTypeNullability.DEFINITELY_NOT_NULL
            )
                emit(Op.NPE, t)
            if (
                to.isNullableAny() ||
                    (to.classifierOrNull is IrTypeParameterSymbol &&
                        (to.classifierOrNull as IrTypeParameterSymbol).owner.superTypes.all {
                            it.isNullableAny()
                        })
            ) {
                val r = d(w)
                conv(t, 0, r, ek)
                return r
            }
            val b = tmp()
            isType(t, to, b, a.type, isCast = true)
            val ok = Label()
            jmp(ok, Op.JNZ, b)
            val p = f.n
            f.add(Op.CCE)
            f.add(t)
            fix('S', (to.classOrNull?.owner?.kotlinFqName?.asString() ?: "T"), p)
            mark(ok)
            val r = d(w)
            conv(t, 0, r, ek)
            return r
        }
        IrTypeOperator.SAFE_CAST -> {
            noArrayCheck(opType(e.typeOperand), a.type)
            val t = tmp()
            evTo(a, t, 0)
            val b = tmp()
            isType(t, e.typeOperand, b, a.type)
            val ok = Label()
            jmp(ok, Op.JNZ, b)
            emit(Op.NUL, t)
            mark(ok)
            val r = d(w)
            conv(t, 0, r, ek)
            return r
        }
        IrTypeOperator.SAM_CONVERSION -> {
            val c = e.typeOperand.classOrNull!!.owner
            val b = tmp()
            evTo(a, b, 0)
            val end = Label()
            if (a.type.isNullable()) jmp(end, Op.JNUL, b)
            if (g.isInterp(c)) {
                emit(Op.MOVO, b, samObj(c, b))
                mark(end)
                return b
            }
            toSam(c, b)
            mark(end)
            return b
        }
        else -> no("type operator ${e.operator}")
    }
}

/**
 * Kotlin/JVM wraps a function value wrongly if it is `suspend` and returns a value class around an
 * object, such as a [Result]: the caller gets a result inside of a result (KT-84305 fixed this only
 * for lambdas).
 */
private fun FnGen.checkSam(c: IrClass) {
    val wrong =
        g.jvm &&
            c.functions.any { m ->
                val r = m.returnType.classOrNull?.owner?.valueClassRepresentation
                m.isSuspend &&
                    r is InlineClassRepresentation<*> &&
                    kindOf(r.underlyingType as IrType) == 0
            }
    if (wrong) no("lambda as ${c.name}, a suspend function that returns a value class")
}

/**
 * The function in the register [b] as an object of [c]. The installed app has one entry for all
 * functions that become a [c], so nothing here may depend on the first one of them: not on whether
 * it is a reference such as `::compare`, and not on its type arguments.
 */
private fun FnGen.toSam(c: IrClass, b: Int) {
    checkSam(c)
    // An interface from Java can name `equals` and the like once more.
    val method = c.functions.first { it.modality == Modality.ABSTRACT && !it.isMethodOfAny() }
    val n = method.parameters.count { it.kind != IrParameterKind.DispatchReceiver }
    val suspends = method.isSuspend
    val function = if (suspends) g.builtIns.suspendFunctionN(n) else g.builtIns.functionN(n)
    native(
        Native(
            "sam:" + Keys.cls(c) + (if (suspends) "!s" else ""),
            if (g.isApp(c)) c.outerFile() else null,
            "sam",
            c.symbol.starProjectedType,
            extra = function.symbol.typeWith(List(n + 1) { g.builtIns.anyNType }),
        ),
        b,
    )
}

/** Lambda as an object of a `fun interface` that exists only in the patch. */
private fun FnGen.samObj(c: IrClass, clo: Int): Int {
    val o = tmp()
    emit2(Op.NEW, o, 'C', g.samCls(c))
    emit(Op.SFO, o, 0, clo)
    return o
}

/**
 * kotlinx.serialization finds a serializer through a reified type, which an interpreted class does
 * not have: put it together from the generated `serializer()` functions.
 */
internal fun FnGen.serializer(t0: IrType): Int {
    val t = subst(t0) as? IrSimpleType ?: no("serializer of a dynamic type")
    val builtins = "kotlinx.serialization.builtins"
    fun call(f: IrSimpleFunction, a: List<Int>): Int =
        invoke(f, List(f.typeParameters.size) { null }, null, null) { i, dst, k ->
                if (i < a.size) {
                    conv(a[i], 0, dst, k)
                    true
                } else false
            }
            .first
    fun arg(i: Int) =
        serializer(
            (t.arguments[i] as? IrTypeProjection)?.type ?: no("serializer of a star projection")
        )
    val c = t.classOrNull?.owner ?: no("serializer of a type parameter")
    val n = c.kotlinFqName.asString()
    val s =
        when {
            n == "kotlin.collections.List" || n == "kotlin.collections.Collection" ->
                call(g.refs(builtins, "ListSerializer").single(), listOf(arg(0)))
            n == "kotlin.collections.Set" ->
                call(g.refs(builtins, "SetSerializer").single(), listOf(arg(0)))
            n == "kotlin.collections.Map" ->
                call(g.refs(builtins, "MapSerializer").single(), listOf(arg(0), arg(1)))
            g.isApp(c) -> {
                val co =
                    if (c.kind == ClassKind.OBJECT) c
                    else c.companionObject() ?: no("no serializer for ${c.name}")
                val f =
                    co.functions.firstOrNull {
                        it.name.asString() == "serializer" &&
                            it.parameters.size == c.typeParameters.size + 1
                    } ?: no("no serializer for ${c.name}")
                call(f, listOf(obj(co, -1)) + c.typeParameters.indices.map { arg(it) })
            }
            else -> {
                val f =
                    g.refs(builtins, "serializer").firstOrNull {
                        it.parameters.size == 1 &&
                            (it.parameters[0].type.classOrNull?.owner?.parent as? IrClass) === c
                    } ?: no("serializer for $n")
                call(f, listOf(obj(f.parameters[0].type.classOrNull!!.owner, -1)))
            }
        }
    if (!t.isMarkedNullable()) return s
    return call(g.refs(builtins, "<get-nullable>").single(), listOf(s))
}

internal fun FnGen.appType(t: IrType?): Boolean =
    t is IrSimpleType &&
        (t.classOrNull?.owner?.let { g.isApp(it) } == true ||
            t.arguments.any { appType((it as? IrTypeProjection)?.type) })

/** The number of an array type of unsigned values, or -1. */
internal fun FnGen.unsignedArray(t: IrType): Int =
    UNSIGNED_ARRAYS.indexOf(t.classOrNull?.owner?.kotlinFqName?.asString())

internal fun FnGen.unsigned(kind: Int, elements: List<IrVarargElement>): Int {
    val b = alloc(3)
    native(rtn("spreadNew"), b)
    val l = tmp()
    emit(Op.MOVO, l, b)
    for (el in elements) {
        emit(Op.MOVO, b, l)
        if (el is IrSpreadElement) {
            evTo(el.expression, b + 1, 0)
            native(rtn("spreadAll"), b)
        } else {
            evTo(el as IrExpression, b + 1, 0)
            native(rtn("spreadAdd"), b)
        }
    }
    emit(Op.MOVO, b, l)
    emit(Op.LDI, b + 1, kind)
    native(rtn("unsignedArr"), b)
    return b
}

internal fun FnGen.vararg(e: IrVararg, w: Int): Int {
    val taken = varargOf
    varargOf = null
    val un = unsignedArray(e.type)
    if (un >= 0) return unsigned(un, e.elements)
    // Entries of an enum in an update are not Serializable. Whoever takes both an entry and a text
    // takes everything.
    val isMixed =
        e.varargElementType.classFqName?.asString() == "java.io.Serializable" &&
            e.elements.any { x -> (x as? IrExpression)?.type.enumOfUpdate(g) != null }
    for (x in e.elements) if (x is IrSpreadElement)
        noRealEnumSpread(e.varargElementType, x.expression)
    else noRealEnum("an array", e.varargElementType, x as IrExpression)
    val of = if (isMixed) g.builtIns.anyNType else subst(e.varargElementType)
    val isOpen = g.jvm && of.classifierOrNull is IrTypeParameterSymbol
    val isMade = of.classOrNull?.owner?.let(g::isInterp) == true
    val bound = taken?.takeIf { isOpen || isMade }?.let(::elementOf)?.takeIf { isOpen }
    val et = bound ?: of
    // the interpreter takes any array
    val instead = taken?.takeIf { bound != null && isInUpdate(it) }?.let { g.builtIns.anyNType }
    val ak = kindOf(e.varargElementType).let { if (e.type.isPrimArray()) it else 0 }
    val els = e.elements
    val arr = tmp()
    val i = tmp()
    if (els.none { it is IrSpreadElement }) {
        emit(Op.LDI, i, els.size)
        newArr(arr, i, ak, et, instead)
        for ((x, el) in els.withIndex()) {
            val m = top
            val t = tmp()
            evTo(el as IrExpression, t, ak)
            val ix = tmp()
            emit(Op.LDI, ix, x)
            aset(ak, arr, ix, t)
            top = m
        }
        return arr
    }
    val b = alloc(3)
    native(rtn("spreadNew"), b)
    val l = tmp()
    emit(Op.MOVO, l, b)
    for (el in els) {
        emit(Op.MOVO, b, l)
        if (el is IrSpreadElement) {
            evTo(el.expression, b + 1, 0)
            native(rtn("spreadAll"), b)
        } else {
            evTo(el as IrExpression, b + 1, 0)
            native(rtn("spreadAdd"), b)
        }
    }
    emit(Op.MOVO, b, l)
    native(rtn("spreadSize"), b)
    emit(Op.MOVP, i, b)
    newArr(arr, i, ak, et, instead)
    emit(Op.MOVO, b, l)
    emit(Op.MOVO, b + 1, arr)
    native(rtn("spreadFill"), b)
    return arr
}

internal fun IrType.isPrimArray() =
    classOrNull?.owner?.let {
        val n = it.name.asString()
        n.endsWith("Array") &&
            n != "Array" &&
            (it.parent as? IrPackageFragment)?.packageFqName?.asString() == "kotlin"
    } == true

/**
 * @param instead for the elements if the installed app cannot make an array of [et]. If it cannot
 *   do that either, or without it, the update is refused.
 */
internal fun FnGen.newArr(d: Int, n: Int, k: Int, et: IrType, instead: IrType? = null) {
    val static = g.builtIns.arrayClass.typeWith(et)
    if (k == 0 && Keys.isOfUpdate(static, inCode = true)) {
        noOtherArray(static.arrayShape()!!)
        return newArrayOfUpdate(d, n, static)
    }
    // CLR varargs of reference types such as Pair need a typed array. Boxed
    // primitives in erased generic calls still travel in an object array.
    fun needsTypedArray() = g.jvm || (g.clr && kindOf(et.makeNotNull()) == 0)
    if (
        k == 0 &&
            needsTypedArray() &&
            !(et.classifierOrNull is IrTypeParameterSymbol) &&
            !(et.classOrNull?.owner?.let { g.isInterp(it) || it.isAny() } ?: true)
    ) {
        val exact = arrayOf(et)
        // an array of arrays may also be a more general one if the installed app has only that
        val general = Native("arr:" + Keys.ty(et.makeNotNull()), exact.file, "arr", et)
        val other = instead?.takeIf { it.classOrNull?.owner?.isAny() == false }?.let(::arrayOf)
        if (instead == null) {
            val b = tmp()
            emit(Op.MOVP, b, n)
            native(listOf(exact, general).find(g::offers) ?: general, b)
            // what the app lacks does not change the function
            f.fixes.last().means = exact.key
            emit(Op.MOVO, d, b)
        } else {
            newArrayBy(d, n, listOfNotNull(exact, other).find(g::offers) ?: other, exact.key)
        }
    } else emit(Op.NAR, d, n, k)
}

/**
 * Makes an array in [d] with [maker], or an `Object[]` without one. Which one it is depends on the
 * installed app, so the code is as long in every app and counts as [meaning].
 */
internal fun FnGen.newArrayBy(d: Int, n: Int, maker: Native?, meaning: String) {
    val start = f.n
    if (maker != null) {
        emit(Op.MOVP, d, n)
        native(maker, d)
    } else {
        // just as long, so that all jumps stay the same
        emit(Op.NAR, d, n, 0)
        repeat(2) { emit(Op.NOP) }
    }
    f.same[start] = f.n to "$meaning $d $n"
}

private fun FnGen.arrayOf(t: IrType) =
    Native("arr:" + Keys.element(t.makeNotNull()), t.classOrNull!!.owner.fileIfApp(), "arr", t)

/**
 * What the JVM knows about the elements of `vararg all: T`, null if that is nothing. With `T :
 * Shape` it takes a `Shape[]`.
 */
private fun FnGen.elementOf(p: IrValueParameter): IrType? =
    if (g.jvm) bound(p.varargElementType!!, isInUpdate(p)) else null

/** Then the interpreter calls the function, and that takes any array. */
private fun FnGen.isInUpdate(p: IrValueParameter): Boolean {
    val fn = p.parent as IrFunction
    return fn.isLocalFn() ||
        g.moved?.invoke(fn) == true ||
        fn.parentClassOrNull?.let { g.isInterp(it) } == true
}

private fun FnGen.bound(t: IrType, isOwn: Boolean): IrType? {
    val p = (t.classifierOrNull as? IrTypeParameterSymbol)?.owner
    if (p == null) return t.takeIf { it.classOrNull?.owner?.isAny() == false }
    val first = p.superTypes.firstOrNull() ?: return null
    // The JVM takes the class. The code that calls the function for an update takes the first one.
    val c =
        p.superTypes.firstNotNullOfOrNull { b ->
            b.classOrNull?.owner?.takeIf { !it.isInterface && !it.isAny() }
        }
    val i = first.classOrNull?.owner?.takeIf { it.isInterface }
    if (c != null && i != null && !isOwn)
        no(
            "the installed app cannot take an array of ${p.name}, because the interface ${i.name} " +
                "comes before the class ${c.name} in its bounds. Use a list, or put the class " +
                "first in the next store build"
        )
    return bound(first, isOwn)
}

/** An empty array in [d] for a `vararg` that a call with these type arguments leaves out. */
internal fun FnGen.emptyVararg(
    d: Int,
    p: IrValueParameter,
    types: Map<IrTypeParameterSymbol, IrType>,
) {
    val n = tmp()
    emit(Op.LDI, n, 0)
    val declared = p.varargElementType!!
    if (p.type.isPrimArray()) return newArr(d, n, kindOf(declared), declared)
    val actual = subst(declared.substitute(types))
    val c = actual.classOrNull?.owner
    val any = g.builtIns.anyNType
    if (c == null) newArr(d, n, 0, elementOf(p) ?: any, any.takeIf { isInUpdate(p) })
    else if (g.isInterp(c)) {
        elementOf(p)
        newArr(d, n, 0, actual)
    } else {
        val isMissing = !c.isAny() && g.jvm && !g.offers(arrayOf(actual))
        // what the function takes at least
        val instead = if (!isMissing || isInUpdate(p)) any else elementOf(p) ?: any
        newArr(d, n, 0, actual, instead)
    }
}

internal fun FnGen.aset(k: Int, a: Int, i: Int, v: Int) {
    when (k) {
        0 -> emit(Op.ASO, a, i, v)
        5 -> emit(Op.ASI, a, i, v)
        else -> emit(Op.AST, a, i, v, k)
    }
}

fun FnGen.rtn(n: String): Native {
    val s = g.rt(n)
    return Native("call:" + Keys.fn(s), null, "call", s)
}

// ---- fields
/** Puts the object in [r] into a new cell, and that into [r]. */
internal fun FnGen.newCell(r: Int) {
    val c = tmp()
    emit(Op.CEL, c)
    emit(Op.CSO, c, r)
    emit(Op.MOVO, r, c)
}

/** Reads the field number [i] of the interpreted object in [o]. */
internal fun FnGen.read(fl: IrField, d: Int, o: Int, i: Int) {
    val k = kindOf(fl.type)
    if (fl.isVolatile()) {
        val c = tmp()
        emit(Op.GFO, c, o, i)
        emit(if (k == 0) Op.CGO else Op.CGP, d, c)
    } else emit(if (k == 0) Op.GFO else Op.GFP, d, o, i)
}

/** Writes [v] into the field number [i] of the interpreted object in [o]. */
internal fun FnGen.write(fl: IrField, o: Int, i: Int, v: Int) {
    val k = kindOf(fl.type)
    if (fl.isVolatile()) {
        val c = tmp()
        emit(Op.GFO, c, o, i)
        emit(if (k == 0) Op.CSO else Op.CSP, c, v)
    } else emit(if (k == 0) Op.SFO else Op.SFP, o, i, v)
}

/** Writes the object in [r] into the property [p] of a file or an object. */
internal fun FnGen.setStatic(p: IrProperty, r: Int) {
    if (p.backingField!!.isVolatile()) {
        val c = tmp()
        emit2(Op.GST, c, 'V', g.propStatic(p))
        emit(Op.CSO, c, r)
    } else fix1(Op.SST, 'V', g.propStatic(p), r)
}

private fun FnGen.fieldOwner(fl: IrField): IrClass? = fl.parent as? IrClass

internal fun FnGen.getField(e: IrGetField, w: Int): Int {
    val fl = e.symbol.owner
    val c = fieldOwner(fl)
    val k = kindOf(fl.type)
    val p = fl.correspondingPropertySymbol?.owner
    val r: Int
    if (p != null && p in g.newProps) {
        e.receiver?.let { effect(it) }
        val t = tmp()
        emit2(Op.GST, t, 'V', g.propStatic(p))
        if (fl.isVolatile()) emit(Op.CGO, t, t)
        r = tmp()
        conv(t, 0, r, k)
    } else if (g.added(fl) != null) {
        val x = g.added(fl)!!
        val o = addedOf(ev(e.receiver!!), x, fl)
        r = tmp()
        read(fl, r, o, g.addedCls(x).fieldIdx[fl]!!)
    } else if (c != null && g.isInterp(c) && fl.name.asString() == "\$stable") {
        r = d(w)
        // of a class in another module nobody knows it, and 8 is always right: unstable
        emit(Op.LDI, r, ((fl.initializer?.expression as? IrConst)?.value as? Int) ?: 8)
    } else if (c != null && g.isInterp(c)) {
        val o = ev(e.receiver ?: no("static field in patch class"))
        r = d(if (k == kindOf(e.type)) w else -1)
        read(
            fl,
            r,
            o,
            g.cls(c, curT, curInst).let { it.fieldIdx[fl.symbol] ?: no("field ${fl.name}") },
        )
    } else {
        ofOther(fl)
        val b = tmp()
        e.receiver?.let { if (fl.isStatic) effect(it) else evTo(it, b, 0) }
        native(
            protectedMember(fl, e.receiver?.type)
                ?: Native(
                    "gf:" + Keys.fld(fl),
                    if (g.isApp(fl)) fl.outerFile() else null,
                    "gf",
                    fl,
                ),
            b,
        )
        r = b
    }
    if (p?.isLateinit == true) {
        val ok = Label()
        jmp(ok, Op.JNN, r)
        emitErr(1, "lateinit property ${p.name} has not been initialized")
        mark(ok)
    }
    if (k != kindOf(e.type)) {
        val t = tmp()
        conv(r, k, t, kindOf(e.type))
        return t
    }
    return r
}

/**
 * Code of another module reads a field directly only with `@JvmField`. Then nobody asks that module
 * whether an update has moved the field.
 */
private fun FnGen.ofOther(fl: IrField) {
    if (!g.isOther(fl) || fl.name.asString() == "\$stable") return
    no("the field ${fl.name} of another module: read it through a function there")
}

/** The object with the added fields of [o]. */
private fun FnGen.addedOf(o: Int, x: Extended, fl: IrField): Int {
    val b = tmp()
    emit(Op.MOVO, b, o)
    native(Native("gx:" + Keys.cls(x.c), x.c.outerFile(), "gx", x.c), b)
    val ok = Label()
    jmp(ok, Op.JNN, b)
    emitErr(
        4,
        "this ${x.c.name} was created by native code with a constructor that the patch does not know, so it has no ${fl.name}",
    )
    mark(ok)
    return b
}

internal fun FnGen.isSet(o: Int, x: Extended, fl: IrField): Int {
    val t = tmp()
    read(fl, t, addedOf(o, x, fl), g.addedCls(x).fieldIdx[fl]!!)
    val z = tmp()
    emit(Op.NUL, z)
    val r = tmp()
    emit(Op.EQR, r, t, z)
    emit(Op.NOT, r, r)
    return r
}

internal fun FnGen.setAdded(o: Int, x: Extended, fl: IrField, v: Int) =
    write(fl, addedOf(o, x, fl), g.addedCls(x).fieldIdx[fl]!!, v)

internal fun FnGen.setField(e: IrSetField) {
    val fl = e.symbol.owner
    noRealEnumIn(fl, e.value)
    val c = fieldOwner(fl)
    val k = kindOf(fl.type)
    val p = fl.correspondingPropertySymbol?.owner
    if (p != null && p in g.newProps) {
        e.receiver?.let { effect(it) }
        val t = tmp()
        evTo(e.value, t, 0)
        setStatic(p, t)
    } else if (g.added(fl) != null) {
        val o = tmp()
        evTo(e.receiver!!, o, 0)
        val v = tmp()
        evTo(e.value, v, k)
        setAdded(o, g.added(fl)!!, fl, v)
    } else if (c != null && g.isInterp(c)) {
        val o = tmp()
        evTo(e.receiver!!, o, 0)
        val v = tmp()
        evTo(e.value, v, k)
        write(fl, o, g.cls(c, curT, curInst).fieldIdx[fl.symbol]!!, v)
    } else {
        ofOther(fl)
        val b = alloc(2)
        if (e.receiver != null && !fl.isStatic) {
            evTo(e.receiver!!, b, 0)
            evTo(e.value, b + 1, k)
        } else evTo(e.value, b, k)
        native(
            protectedMember(fl, e.receiver?.type, set = true)
                ?: Native(
                    "sf:" + Keys.fld(fl),
                    if (g.isApp(fl)) fl.outerFile() else null,
                    "sf",
                    fl,
                ),
            b,
        )
    }
}

// ---- lambdas and references
/**
 * Kotlin 2.5 form of ::f, SAM lambdas and adapted references: a wrapper function plus bound values.
 * Closure layout: free parameters, bound values, captures.
 */
private fun FnGen.richClosure(
    fn: IrSimpleFunction,
    br: List<Pair<Int, Int>>,
    d: Int,
    key: String?,
) {
    val nb = br.size
    val order = fn.parameters.drop(nb) + fn.parameters.take(nb)
    val caps = g.an.free[fn].orEmpty().toList()
    val m = top
    val r =
        GFn(
            fn.name.asString() + "@" + f.name,
            order.map { kindOf(it.type) } + caps.map { if (it in g.an.refs) 0 else capKind(it) },
            if (fn.isSuspend) 0 else kindOf(fn.returnType),
            fn.isSuspend,
        )
    r.capsList = caps
    FnGen(g, r, fn, this, cls, curT, curInst).function(fn, order)
    closure(d, r, br + capRegs(caps), order.size - nb, fn.isSuspend, key)
    top = maxOf(m, d + 1)
}

private fun FnGen.bounds(
    l: List<IrExpression>,
    fn: IrSimpleFunction,
    target: IrDeclaration?,
) = l.mapIndexed { i, e ->
    val t = tmp()
    val k = kindOf(fn.parameters[i].type)
    noRealEnumBound(target, fn.parameters[i], e)
    evTo(e, t, k)
    t to k
}

internal fun FnGen.richFn(e: IrRichFunctionReference, w: Int): Int {
    val fn = e.invokeFunction
    val d = d(w)
    val br = bounds(e.boundValues, fn, e.reflectionTargetSymbol?.owner as? IrDeclaration)
    val sam =
        e.type.classOrNull?.owner?.takeIf {
            !isFn(it) && !it.isAny() && it.kotlinFqName.asString() != "kotlin.Function"
        }
    richClosure(
        fn,
        br,
        d,
        constructorKey(e.origin, fn)
            ?: e.reflectionTargetSymbol?.let {
                adaptedKey(
                    it.owner as IrFunction,
                    fn.parameters.size,
                    e.hasUnitConversion,
                    e.hasSuspendConversion,
                    e.hasVarargConversion,
                )
            },
    )
    if (sam == null) return d
    if (g.isInterp(sam)) return samObj(sam, d)
    val b = tmp()
    emit(Op.MOVO, b, d)
    toSam(sam, b)
    return b
}

internal fun FnGen.richProp(e: IrRichPropertyReference, w: Int): Int {
    val gf = e.getterFunction
    val br = bounds(e.boundValues, gf, e.reflectionTargetSymbol?.owner as? IrDeclaration)
    val b = alloc(2)
    val pk = (e.reflectionTargetSymbol?.owner as? IrProperty)?.let { "prop " + Keys.prop(it) }
    if (gf.body != null) richClosure(gf, br, b, pk) else emit(Op.NUL, b)
    val st = e.setterFunction
    if (st != null && st.body != null) richClosure(st, br, b + 1, null) else emit(Op.NUL, b + 1)
    val nm =
        when (val o = e.reflectionTargetSymbol?.owner) {
            is IrProperty -> o.name
            is IrLocalDelegatedProperty -> o.name
            else -> gf.name
        }.asString()
    val r = d(w)
    f.add(Op.PREF)
    f.add(r)
    fix('S', nm, f.n - 2)
    f.add(b)
    f.add(
        if (e.reflectionTargetSymbol?.owner is IrLocalDelegatedProperty) 0
        else gf.parameters.size - br.size
    )
    return r
}

private fun FnGen.closure(
    d: Int,
    fn: GFn,
    capRegs: List<Pair<Int, Int>>,
    arity: Int,
    susp: Boolean,
    key: String?,
) {
    if (arity > 22) no("lambda with more than 22 parameters")
    val b = alloc(capRegs.size)
    for ((i, c) in capRegs.withIndex()) conv(c.first, c.second, b + i, c.second)
    val p = f.n
    reads(b, capRegs.map { it.second })
    f.add(Op.CLO)
    f.add(d)
    fix('I', fn, p)
    f.add(b)
    f.add(capRegs.size)
    f.add(arity)
    f.add(if (susp) 1 else 0)
    // two references to the same function are equal, also if they come from two modules
    if (key == null) f.add(-1) else fix('S', Keys.forAll(key), p)
}

internal fun FnGen.capRegs(cs: Collection<Any>): List<Pair<Int, Int>> = cs.map { s ->
    when (val l = lookup(s)) {
        is Loc -> l.reg to (if (l.ref) 0 else l.k)
        is SuspArg -> l.reg to 0
        else -> no("inline lambda parameter captured by a real lambda")
    }
}

private fun FnGen.child(fn: IrFunction, suspends: Boolean): GFn {
    val caps = g.an.free[fn].orEmpty().toList()
    val r =
        GFn(
            fn.name.asString() + "@" + f.name,
            fn.parameters.map { kindOf(it.type) } +
                caps.map { if (it in g.an.refs) 0 else capKind(it) },
            if (suspends) 0 else kindOf(fn.returnType),
            suspends,
        )
    r.capsList = caps
    val x = FnGen(g, r, fn, this, cls, curT, curInst)
    x.suspending = caps.filterTo(HashSet()) { vars[it] is SuspArg }
    x.function(fn)
    return r
}

/** @param suspends whether it may suspend, which its type only says if nobody inlines it */
internal fun FnGen.lambda(
    e: IrFunctionExpression,
    d: Int,
    suspends: Boolean = e.function.isSusp,
): Int {
    val fn = e.function
    val m = top
    val c = child(fn, suspends)
    closure(d, c, capRegs(c.capsList), fn.parameters.size, suspends, null)
    top = maxOf(m, d + 1)
    return d
}

internal fun FnGen.localFn(fn: IrFunction): GFn {
    var p: FnGen? = this
    while (p != null) {
        p.localFns[fn]?.let {
            return it
        }
        p = p.parent
    }
    val caps = g.an.free[fn].orEmpty().toList()
    val r =
        GFn(
            fn.name.asString() + "@" + f.name,
            fn.parameters.map { kindOf(it.type) } +
                caps.map { if (it in g.an.refs) 0 else capKind(it) },
            if (fn.isSusp) 0 else kindOf(fn.returnType),
            fn.isSusp,
        )
    r.capsList = caps
    localFns[fn] = r
    FnGen(g, r, fn, this, cls, curT, curInst).function(fn)
    return r
}

/**
 * Kotlin 2.4 makes these from source code. From Kotlin 2.5 there is a [richFn] for each of them,
 * which also names the function behind an adapted one.
 */
internal fun FnGen.fnRef(e: IrFunctionReference, w: Int): Int {
    val fn = e.symbol.owner
    noArrayWithInit(fn)
    val n = fn.parameters.size
    val bound = (0 until n).filter { e.arguments.getOrNull(it) != null }
    val br = bound.map { i ->
        val t = tmp()
        val k = kindOf(fn.parameters[i].type)
        noRealEnumBound(fn, fn.parameters[i], e.arguments[i])
        evTo(e.arguments[i]!!, t, k)
        t to k
    }
    val d = d(w)
    refClosure(
        fn,
        bound,
        br,
        d,
        (0 until e.typeArguments.size).map { e.typeArguments[it]?.let { t -> subst(t) } },
        constructorKey(e.origin, fn) ?: adaptedKey(e, fn) ?: Keys.fn(fn),
    )
    return d
}

/**
 * For `::Handler` if that is a fun interface. The compiler makes the function behind each such
 * reference itself. Two of them are equal wherever they are, also if their types differ.
 */
internal fun constructorKey(origin: IrStatementOrigin?, made: IrFunction): String? =
    made.returnType.classOrNull
        ?.owner
        ?.takeIf { origin == IrStatementOrigin.FUN_INTERFACE_CONSTRUCTOR_REFERENCE }
        ?.let { Keys.cls(it) + ".<init>~sam" }

/**
 * `::Array` with a start value for each element. The bridge for it would need the type of the
 * elements, and without one the store build ends in an internal error of Kotlin 2.4.
 */
private fun noArrayWithInit(fn: IrFunction) {
    val made = (fn as? IrConstructor)?.parentAsClass ?: return
    val type = made.defaultType
    if (fn.parameters.size != 2 || !type.isArray() && !type.isPrimitiveArray()) return
    no(
        "the reference to the array constructor ${made.name} does not work with Kotlin 2.4. Use a " +
            "lambda such as { size, init -> ${made.name}(size, init) }, or Kotlin 2.5"
    )
}

/**
 * For a reference that leaves out a default value, a `vararg` or the result, or that suspends
 * although its function does not. Kotlin 2.4 puts a local function around it, so two of them in
 * different functions would not be equal. The key has the same form as the one in [richFn].
 */
private fun adaptedKey(e: IrFunctionReference, adapter: IrFunction): String? {
    if (e.origin != IrStatementOrigin.ADAPTED_FUNCTION_REFERENCE) return null
    val target = e.reflectionTarget?.owner ?: return null
    return adaptedKey(
        target,
        adapter.parameters.size,
        adapter.returnType.isUnit() && !target.returnType.isUnit(),
        adapter.isSusp && !target.isSusp,
        passesElements(adapter, target),
    )
}

private fun adaptedKey(
    target: IrFunction,
    parameters: Int,
    dropsResult: Boolean,
    suspends: Boolean,
    hasVararg: Boolean,
) =
    Keys.fn(target) +
        "~" +
        parameters +
        (if (dropsResult) "u" else "") +
        (if (suspends) "s" else "") +
        (if (hasVararg) "v" else "")

/**
 * Whether [adapter] calls [target] with single values or none for its `vararg`, and not with an
 * array. Kotlin 2.4 does not look at this for a constructor or if the `vararg` has a default value
 * itself, so two adapted references are equal there that are not with Kotlin 2.5.
 */
private fun passesElements(adapter: IrFunction, target: IrFunction): Boolean {
    if (target !is IrSimpleFunction) return false
    fun isSingle(p: IrValueParameter, a: IrExpression?) =
        p.varargElementType != null &&
            p.defaultValue == null &&
            (a == null || a is IrVararg && a.elements.any { it !is IrSpreadElement })
    var found = false
    adapter.body?.acceptVoid(
        object : IrVisitorVoid() {
            override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

            override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                if (expression.symbol == target.symbol)
                    found =
                        target.parameters.withIndex().any { (i, p) ->
                            isSingle(p, expression.arguments[i])
                        }
                super.visitFunctionAccess(expression)
            }
        }
    )
    return found
}

private fun FnGen.refClosure(
    fn: IrFunction,
    bound: List<Int>,
    br: List<Pair<Int, Int>>,
    d: Int,
    targs: List<IrType?>,
    key: String?,
) {
    val n = fn.parameters.size
    val un = (0 until n) - bound.toSet()
    val m = top
    val caps =
        if (fn.isLocalFn()) g.an.free[fn].orEmpty().toList()
        else if (fn is IrConstructor && fn.parentAsClass.isInsideCode())
            g.an.free[fn.parentAsClass].orEmpty().toList()
        else emptyList()
    val r =
        GFn(
            "ref " + fn.name,
            un.map { 0 } +
                br.map { it.second } +
                caps.map { if (it in g.an.refs) 0 else capKind(it) },
            0,
            fn.isSusp,
        )
    r.capsList = caps
    val x = FnGen(g, r, r, this, cls, curT, curInst)
    val un0 = un.map { x.tmp() }
    val b0 = br.map { x.tmp() }
    for (c in caps) {
        x.bindParam(c, capKind(c))
        x.vars[c] = Loc((x.vars[c] as Loc).reg, capKind(c), c in g.an.refs)
    }
    val rk =
        x.invoke(
            fn,
            targs,
            null,
            null,
            { i, dst, k ->
                val u = un.indexOf(i)
                if (u >= 0) x.conv(un0[u], 0, dst, k)
                else x.conv(b0[bound.indexOf(i)], br[bound.indexOf(i)].second, dst, k)
                true
            },
        )
    x.conv(rk.first, rk.second, rk.first, 0)
    if (fn !is IrConstructor && fn.returnType.isUnit()) x.emit(Op.RTU) else x.emit(Op.RTO, rk.first)
    x.finish()
    closure(d, r, br + capRegs(caps), un.size, fn.isSusp, key)
    top = maxOf(m, d + 1)
}

internal fun FnGen.propRef(e: IrPropertyReference, w: Int): Int {
    val p = e.symbol.owner
    val gt = e.getter?.owner
    val n = e.arguments.size
    val bound = (0 until n).filter { e.arguments[it] != null }
    val br = bound.map { i ->
        val t = tmp()
        gt?.let { noRealEnumBound(it, it.parameters[i], e.arguments[i]) }
        evTo(e.arguments[i]!!, t, 0)
        t to 0
    }
    val b = alloc(2)
    val ar = n - bound.size
    if (gt != null) refClosure(gt, bound, br, b, emptyList(), Keys.fn(gt))
    else no("property reference without getter")
    val st = e.setter?.owner
    if (st != null) refClosure(st, bound, br, b + 1, emptyList(), null) else emit(Op.NUL, b + 1)
    val r = d(w)
    f.add(Op.PREF)
    f.add(r)
    fix('S', p.name.asString(), f.n - 2)
    f.add(b)
    f.add(ar)
    return r
}

// ---- new objects
internal fun FnGen.primElem(n: String): IrType? {
    val b = g.builtIns
    return when (n) {
        "IntArray" -> b.intType
        "LongArray" -> b.longType
        "ByteArray" -> b.byteType
        "ShortArray" -> b.shortType
        "CharArray" -> b.charType
        "BooleanArray" -> b.booleanType
        "FloatArray" -> b.floatType
        "DoubleArray" -> b.doubleType
        else -> null
    }
}

fun FnGen.newObj(
    c: IrClass,
    ctor: IrConstructor,
    targs: Map<IrTypeParameterSymbol, IrType>,
    arg: (Int) -> IrExpression?,
): Int =
    newObjA(c, ctor) { i, dst, k ->
        val a = arg(i)
        if (a != null) {
            evTo(a, dst, k)
            true
        } else false
    }

internal fun FnGen.newObjA(c: IrClass, ctor: IrConstructor, arg: (Int, Int, Int) -> Boolean): Int =
    newObjA(c, ctor, {}, arg)

/**
 * @param made gets the register with the object before its constructor runs, if that is possible
 */
internal fun FnGen.newObjA(
    c: IrClass,
    ctor: IrConstructor,
    made: (Int) -> Unit,
    arg: (Int, Int, Int) -> Boolean,
): Int {
    val gc = g.cls(c, if (c.isInsideCode()) curT else emptyMap(), curInst)
    val o = tmp()
    emit2(Op.NEW, o, 'C', gc)
    var cc: GCls? = gc
    while (cc != null) {
        for (s in cc.caps) {
            val l = lookup(s) as? Loc ?: no("inline lambda captured by local class")
            emit(if (l.ref || l.k == 0) Op.SFO else Op.SFP, o, cc.fieldIdx[s]!!, l.reg)
        }
        cc = cc.sup
    } // a base class keeps its own copy of a captured value
    if (gc.nativeBridge != null && !gc.nativeRootArgs) {
        val b = tmp()
        emit(Op.MOVO, b, o)
        bridgeNew(gc, null, b)
        emit(Op.MOVO, o, b)
    }
    // Otherwise only the call of the library's constructor makes what native code gets to see.
    if (gc.nativeBridge == null || !gc.nativeRootArgs) made(o)
    callCtorA(o, ctor, arg)
    return o
}

private fun GCls.allCaps(): List<Any> {
    val r = ArrayList(caps)
    var s = sup
    while (s != null) {
        r.addAll(s.caps)
        s = s.sup
    }
    return r.distinct()
}

private fun GCls.fieldIdx2(s: Any): Int = fieldIdx[s] ?: sup!!.fieldIdx2(s)

fun FnGen.bridgeNew(gc: GCls, superCtor: IrConstructor?, b: Int) {
    val info = g.bridgeInfo[gc.nativeBridge!!]!!
    native(
        Native(
            gc.nativeBridge!! + (superCtor?.let { "#" + Keys.fn(it) } ?: ""),
            appFileOf(info),
            "bridge",
            superCtor,
            extra = info,
            owner = gc.bridgeOwner,
        ),
        b,
    )
}

internal fun FnGen.appFileOf(i: Pair<IrClass?, List<IrClass>>): IrFile? =
    (listOfNotNull(i.first) + i.second)
        .firstOrNull { g.isApp(it) && it.visibility == DescriptorVisibilities.PRIVATE }
        ?.outerFile()
        ?: (listOfNotNull(i.first) + i.second).firstOrNull { g.isApp(it) }?.outerFile()

fun FnGen.callCtorOn(o: Int, ctor: IrConstructor, arg: (Int) -> IrExpression?) =
    callCtorA(o, ctor) { i, dst, k ->
        val a = arg(i)
        if (a != null) {
            evTo(a, dst, k)
            true
        } else false
    }

private fun FnGen.callCtorA(o: Int, ctor: IrConstructor, arg: (Int, Int, Int) -> Boolean) {
    val ps = ctor.parameters
    val cf = g.ctorFn(ctor, curT, curInst)
    val b = alloc(ps.size + 1)
    emit(Op.MOVO, b, o)
    args(ctor, b + 1, emptyMap(), arg)
    if (ctor.parentAsClass.isInner) {
        val i = ps.indexOfFirst { it.kind == IrParameterKind.DispatchReceiver }
        if (i >= 0) {
            val gc = g.cls(ctor.parentAsClass, emptyMap())
            emit(
                Op.SFO,
                o,
                gc.fieldIdx[(ctor.parentAsClass.parent as IrClass).thisReceiver!!.symbol]!!,
                b + 1 + i,
            )
        }
    }
    op(Op.CALI, 'I', cf, b)
    emit(Op.MOVO, o, b)
}

private val UNSIGNED_ARRAYS =
    listOf("kotlin.UByteArray", "kotlin.UShortArray", "kotlin.UIntArray", "kotlin.ULongArray")
