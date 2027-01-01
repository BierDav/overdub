// Calls: their arguments, default values, super calls and inlining.
@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.op.Op
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*
import org.jetbrains.kotlin.types.Variance

/** Functions of Kotlin that the compiler replaces itself. */
private val SPECIAL =
    listOf("arrayOf", "arrayOfNulls", "emptyArray", "enumValues", "enumValueOf", "reflect.typeOf")
        .mapTo(HashSet()) { "kotlin.$it" } + "kotlinx.cinterop.staticCFunction"

private val CCALL = org.jetbrains.kotlin.name.FqName("kotlinx.cinterop.internal.CCall")

private val skip =
    setOf(
        "sourceInformation",
        "sourceInformationMarkerStart",
        "sourceInformationMarkerEnd",
        "traceEventStart",
        "traceEventEnd",
    )

internal fun FnGen.call(e: IrCall, w: Int): Int {
    val read = ignored !== e
    val r = call0(e, w)
    val rk = r.second
    val ek = kindOf(e.type)
    if (e.type.isNothing()) {
        // If it returns after all, because of a wrong cast, native code throws here as well.
        val nothing = tmp()
        emit(Op.NUL, nothing)
        emit(Op.THR, nothing)
    }
    // a function of type Unit leaves nothing in the register
    if (e.type.isUnit() && read) return d(w).also { emit(Op.UNT, it) }
    if (rk == ek || e.type.isNothing() || e.type.isUnit()) return r.first
    val t = d(w)
    conv(r.first, rk, t, ek)
    return t
}

private fun FnGen.call0(e: IrCall, w: Int): Pair<Int, Int> {
    if (e in tails && tailFn!!.parameters.none { it.symbol in g.an.refs }) return tailCall(e)
    val fn0 = e.symbol.owner
    val n = fn0.name.asString()
    val a = e.arguments
    val pkg = (fn0.parent as? IrPackageFragment)?.packageFqName?.asString()
    val pcn = fn0.parentClassOrNull?.kotlinFqName?.asString()
    if (n == "<unsafe-coerce>") {
        val c = a[0] as? IrConst
        if (c == null) {
            val b = tmp()
            val fk = kindOf(a[0]!!.type)
            evTo(a[0]!!, b, fk)
            native(
                Native(
                    "coerce:" + Keys.ty(a[0]!!.type) + ">" + Keys.ty(e.type),
                    null,
                    "coerce",
                    a[0]!!.type,
                    extra = e,
                ),
                b,
            )
            return b to kindOf(e.type)
        }
        if (c.value == null) {
            val r = d(w)
            emit(Op.NUL, r)
            return r to 0
        }
        if (e.type.classOrNull?.owner?.isValue != true) no("unsafe-coerce to ${Keys.ty(e.type)}")
        val b = tmp()
        native(
            Native("zero:" + Keys.ty(e.type) + "=" + c.value, null, "zero", e.type, extra = e),
            b,
        )
        return b to 0
    }
    if (pkg == "kotlin.internal.ir")
        builtin(n, e, w)?.let {
            return it
        }
    if (pkg == "androidx.compose.runtime") {
        if (n in skip) return tmp() to 0
        if (n == "isTraceInProgress") {
            val r = d(w)
            emit(Op.LDI, r, 0)
            return r to 1
        }
    }
    if (pcn != null && pcn.startsWith("kotlin.")) {
        prim(pcn, n, e, w)?.let {
            return it
        }
    }
    if (n == "invoke" && pcn != null && isFn(fn0.parentAsClass)) {
        val rc = a[0]
        val inputs = (rc?.type as? IrSimpleType)?.arguments.orEmpty()
        for ((given, type) in a.drop(1).zip(inputs)) type.typeOrNull?.let {
            noRealEnum("a lambda", it, given)
        }
        val lam = (rc as? IrGetValue)?.let { vars[it.symbol] as? LamArg }
        if (lam != null)
            return inlineLambda(lam, a.drop(1).map { it!! }, w, kindOf(e.type)) to kindOf(e.type)
        val b = alloc(a.size)
        val suspends = (rc as? IrGetValue)?.let { vars[it.symbol] as? SuspArg }
        for (i in a.indices) if (i == 0 && suspends != null) emit(Op.MOVO, b, suspends.reg)
        else evTo(a[i]!!, b + i, 0)
        val s = fn0.isSuspend || suspends != null
        emit(if (s) Op.CALFS else Op.CALF, a.size - 1, b)
        if (s) needSuspend("invoke")
        return b to 0
    }
    if (pkg == "kotlin" && n == "<get-isInitialized>") {
        val a0 = a[0]
        if (a0 is IrRichPropertyReference) {
            val p = a0.reflectionTargetSymbol?.owner as? IrProperty ?: no("isInitialized")
            val c = p.parentClassOrNull
            val b = tmp()
            a0.boundValues.firstOrNull()?.let { evTo(it, b, 0) }
            if (c != null && g.isInterp(c)) {
                val t = tmp()
                p.backingField!!.let { read(it, t, b, g.cls(c, emptyMap()).fieldIdx[it.symbol]!!) }
                val z = tmp()
                emit(Op.NUL, z)
                val r = tmp()
                emit(Op.EQR, r, t, z)
                emit(Op.NOT, r, r)
                return r to 1
            }
            if (p in g.newProps) no("isInitialized on a new property")
            g.added(p.backingField)?.let {
                return isSet(b, it, p.backingField!!) to 1
            }
            native(Native("isinit:" + Keys.prop(p), p.outerFile(), "isinit", p.backingField), b)
            return b to 1
        }
        val pr = a0 as? IrPropertyReference ?: no("isInitialized")
        val p = pr.symbol.owner
        val c = p.parentClassOrNull
        if (c != null && g.isInterp(c)) {
            val o = ev(pr.dispatchReceiver ?: pr.arguments[0]!!)
            val t = tmp()
            p.backingField!!.let { read(it, t, o, g.cls(c, emptyMap()).fieldIdx[it.symbol]!!) }
            val z = tmp()
            emit(Op.NUL, z)
            val r = tmp()
            emit(Op.EQR, r, t, z)
            emit(Op.NOT, r, r)
            return r to 1
        }
        val b = tmp()
        pr.arguments.firstOrNull()?.let { evTo(it!!, b, 0) }
        g.added(p.backingField)?.let {
            return isSet(b, it, p.backingField!!) to 1
        }
        native(Native("isinit:" + Keys.prop(p), p.outerFile(), "isinit", p.backingField), b)
        return b to 1
    }
    if (
        (n == "encodeToString" || n == "decodeFromString") &&
            fn0.real().let {
                it.isInline &&
                    it.parentClassOrNull?.kotlinFqName?.asString() ==
                        "kotlinx.serialization.json.Json"
            } &&
            e.typeArguments.size == 1 &&
            appType(e.typeArguments[0]?.let { subst(it) })
    ) {
        val f =
            fn0.real().parentAsClass.functions.first {
                it.name == fn0.name && !it.isInline && !it.isFakeOverride && it.parameters.size == 3
            }
        val s = tmp()
        val r = tmp()
        evTo(a[0]!!, r, 0)
        val x = tmp()
        evTo(a[1]!!, x, 0)
        emit(Op.MOVO, s, serializer(e.typeArguments[0]!!))
        return invoke(f, listOf(null), null, null) { i, dst, k ->
            conv(if (i == 0) r else if (i == 1) s else x, 0, dst, k)
            true
        }
    }
    g.inlineTarget(e)?.let {
        return inline(it, e, w) to kindOf(e.type)
    }
    val fr = fn0.real()
    val rc = fr.parentClassOrNull
    if (
        rc != null &&
            g.isInterp(rc) &&
            rc.kind == ClassKind.ENUM_CLASS &&
            (fr.body is IrSyntheticBody || g.isOther(rc) && isOfEnum(fr))
    ) {
        val b = alloc(2)
        if (n == "valueOf") {
            evTo(a[0]!!, b + 1, 0)
        }
        if (n == "values") noOtherArray(ArrayShape(1, rc))
        emit2(Op.GST, b, 'V', g.enumStatic(rc))
        native(
            rtn(
                when (n) {
                    "values" -> "enumCopy"
                    "valueOf" -> "enumByName"
                    else -> "enumList"
                }
            ),
            b,
        )
        return b to 0
    }
    if (
        pcn != null && fn0.parentClassOrNull?.let { g.isInterp(it) } == true ||
            rc?.kotlinFqName?.asString() == "kotlin.Enum" &&
                a.isNotEmpty() &&
                a[0]?.type?.let(::subst)?.classOrNull?.owner?.let { g.isInterp(it) } == true
    ) {
        val isSuper = e.superQualifierSymbol != null
        if (rc?.kotlinFqName?.asString() == "kotlin.Enum" && (isSuper || ofAny(fr) == null)) {
            val o = ev(a[0]!!)
            when (n) {
                "toString",
                "<get-name>" -> {
                    val r = d(w)
                    emit(Op.GFO, r, o, 0)
                    return r to 0
                }
                "<get-ordinal>" -> {
                    val r = d(w)
                    emit(Op.GFP, r, o, 1)
                    return r to 5
                }
                "compareTo" -> {
                    val p = tmp()
                    emit(Op.GFP, p, o, 1)
                    val q = ev(a[1]!!)
                    val s = tmp()
                    emit(Op.GFP, s, q, 1)
                    val r = d(w)
                    // not only which one comes first, but also how far they are apart
                    emit(Op.SUB, r, p, s)
                    return r to 5
                }
            }
        }
    }
    val ta = List(e.typeArguments.size) { e.typeArguments[it]?.let { t -> subst(t) } }
    // T.toString()/hashCode()/equals on interpreted receivers go through kotlin.Any
    return invoke(
        fn0,
        ta,
        e.superQualifierSymbol,
        { a[it] },
        { i, dst, k ->
            val x = a[i]
            if (x != null) {
                evTo(x, dst, k)
                true
            } else false
        },
    )
}

/** What asks for the `java.lang.Class` of a class or an object. */
private val JAVA_CLASS =
    listOf("java", "javaClass", "javaObjectType", "javaPrimitiveType").mapTo(HashSet()) {
        "kotlin.jvm.<get-$it>"
    }

/** A class that exists only in the update has no `java.lang.Class`, so [e] cannot ask for it. */
private fun FnGen.checkJavaClass(e: IrExpression) {
    val type =
        when (e) {
            is IrClassReference -> e.classType
            is IrGetClass -> e.argument.type
            else -> e.type
        }
    val c = subst(type).classOrNull?.owner ?: return
    if (!g.isInterp(c)) return
    val name = if (c.name.isSpecial) "an anonymous object" else "${c.kotlinFqName}"
    no(
        "$name exists only in the update or is replaced by it, so it has no Java class. " +
            "Keep ::class.java and javaClass of it out of the update, or ship a new store build"
    )
}

/** Generic call. Result register and its kind. */
internal fun FnGen.invoke(
    fn0: IrFunction,
    targs: List<IrType?>,
    superQ: IrClassSymbol?,
    peek: ((Int) -> IrExpression?)? = null,
    arg: (Int, Int, Int) -> Boolean,
): Pair<Int, Int> {
    ofAny(fn0)
        ?.takeIf { superQ == null }
        ?.let {
            return invoke(it, emptyList(), null, peek, arg)
        }
    if (fn0 is IrConstructor) {
        val c = fn0.parentAsClass
        noRealEnum(fn0, targs, peek)
        if (g.isInterp(c) && !g.isOther(c)) return newObjA(c, fn0, arg) to 0
        val ps = fn0.parameters
        val b = alloc(maxOf(1, ps.size))
        if (g.createsItself(fn0)) {
            args(fn0, b, given(fn0, targs, peek), arg)
            op(Op.CALI, 'I', g.create(fn0), b)
            return b to 0
        }
        val filler = filler(fn0, peek)
        val plain = tmp()
        if (filler != null) {
            val all = ps.indices.fold(0L) { m, i -> m or (1L shl i) }
            native(Native("new:" + Keys.fn(fn0) + mk(all), null, "new", fn0, all), plain)
        }
        val mask =
            args(fn0, b, given(fn0, targs, peek)) { i, dst, k ->
                arg(i, dst, k) || filler != null && fill(filler, ps[i], plain, dst, k)
            }
        compact(ps, mask, b)
        val te = if (g.jvm && c.name.asString() == "Array") targs.filterNotNull() else emptyList()
        native(
            Native(
                "new:" +
                    Keys.fn(fn0) +
                    mk(mask) +
                    (if (te.isEmpty()) "" else te.joinToString(",", "<", ">") { Keys.tyFull(it) }),
                if (g.isApp(fn0)) fn0.outerFile() else null,
                "new",
                fn0,
                mask,
                te,
            ),
            b,
        )
        return b to 0
    }
    if (fn0.kotlinFqName.asString() in JAVA_CLASS) peek?.invoke(0)?.let(::checkJavaClass)
    // Generated code (Metro DI) may call the JVM static twin of an object or companion
    // function: a declaration that is not part of its class. Use the real one.
    if (
        fn0 is IrSimpleFunction &&
            fn0.parameters.none { it.kind == IrParameterKind.DispatchReceiver }
    )
        (fn0.parent as? IrClass)
            ?.takeIf { g.isApp(fn0) && fn0 !in it.declarations }
            ?.let { p ->
                val o = if (p.kind == ClassKind.OBJECT) p else p.companionObject()
                val r =
                    o?.functions?.firstOrNull {
                        it.name == fn0.name &&
                            it.parameters.size == fn0.parameters.size + 1 &&
                            it.parameters[0].kind == IrParameterKind.DispatchReceiver
                    }
                if (o != null && r != null)
                    return invoke(r, targs, null, null) { i, dst, k ->
                        if (i == 0) {
                            val x = obj(o, -1)
                            if (x != dst) emit(Op.MOVO, dst, x)
                            true
                        } else arg(i - 1, dst, k)
                    }
            }
    // A private member without a declared type can have an anonymous object as its type. That
    // object may be native while this function is interpreted, so call it through the
    // supertype.
    if (fn0 is IrSimpleFunction && superQ == null)
        fn0.parentClassOrNull?.let { ac ->
            if (ac.isInsideCode() && foreign(ac)) {
                val o =
                    fn0.allOverridden().firstOrNull {
                        !it.parentAsClass.isInsideCode() &&
                            !it.isFakeOverride &&
                            it.visibility == DescriptorVisibilities.PUBLIC
                    }
                        ?: no(
                            "${fn0.correspondingPropertySymbol?.owner?.name ?: fn0.name} exists only in the anonymous object of ${(root(ac) as? IrDeclarationWithName)?.name}: give that declaration a type"
                        )
                return invoke(
                    o,
                    List(o.typeParameters.size) { targs.getOrNull(it) },
                    null,
                    peek,
                    arg,
                )
            }
        }
    val fn =
        (fn0 as IrSimpleFunction).real().let { r ->
            if (
                !g.isApp(r) &&
                    !g.isOther(r) &&
                    fn0.isFakeOverride &&
                    r.parentClassOrNull?.visibility?.let {
                        it != DescriptorVisibilities.PUBLIC
                    } == true
            )
                fn0
            else r
        }
    val ps = fn.parameters
    val rk = if (fn.isSuspend) 0 else kindOf(fn.returnType)
    val pc = fn.parentClassOrNull
    if (
        pc != null && ps.firstOrNull()?.kind == IrParameterKind.DispatchReceiver && g.isInterp(pc)
    ) { // method of a patch class
        noRealEnum(fn, targs, peek)
        val b = alloc(ps.size)
        args(fn, b, given(fn, targs, peek), arg)
        val direct =
            superQ != null ||
                fn.visibility == DescriptorVisibilities.PRIVATE ||
                (fn.modality == Modality.FINAL && fn.overriddenSymbols.isEmpty()) ||
                (pc.modality == Modality.FINAL &&
                    pc.kind != ClassKind.INTERFACE &&
                    pc.kind != ClassKind.ENUM_CLASS)
        if (direct) {
            if (!g.hasBody(fn)) no("call of ${fn.name}")
            op(
                if (fn.isSuspend) Op.CALIS else Op.CALI,
                'I',
                g.method(
                    g.cls(pc, if (pc.isInsideCode()) curT else emptyMap(), curInst),
                    fn,
                    if (pc.isInsideCode()) curT else emptyMap(),
                    curInst,
                ),
                b,
            )
        } else {
            val p = f.n
            f.add(if (fn.isSuspend) Op.CALVS else Op.CALV)
            fix('K', Keys.member(fn), p)
            f.add(b)
            f.add(ps.size)
        }
        if (fn.isSuspend) needSuspend(fn.name.asString())
        return b to rk
    }
    if (fn.isLocalFn()) {
        noRealEnum(fn, targs, peek)
        val lf = localFn(fn)
        val n = ps.size + lf.capsList.size
        val b = alloc(maxOf(1, n))
        args(fn, b, given(fn, targs, peek), arg)
        val cr = capRegs(lf.capsList)
        for ((i, c) in cr.withIndex()) conv(c.first, c.second, b + ps.size + i, c.second)
        op(if (fn.isSuspend) Op.CALIS else Op.CALI, 'I', lf, b)
        if (fn.isSuspend) needSuspend(fn.name.asString())
        return b to rk
    }
    val b = alloc(maxOf(1, ps.size))
    noRealEnum(fn, targs, peek)
    val other = g.isOther(fn)
    if (other && fn.isInline && fn.typeParameters.any { it.isReified })
        return reifiedOfOther(fn, targs, b, peek, arg) to rk
    if ((other || g.isApp(fn)) && ps.indices.any { suspends(fn, it, peek?.invoke(it)) }) {
        suspendingCall(fn, targs, b, peek!!, arg)
        return b to 0
    }
    if (g.isApp(fn) || other) {
        args(fn, b, given(fn, targs, peek), arg)
        if (g.isNewMember(fn)) {
            val t = if (superQ != null) g.function(fn) else g.virtual(fn)
            op(if (fn.isSuspend) Op.CALIS else Op.CALI, 'I', t, b)
            if (fn.isSuspend) needSuspend(fn.name.asString())
            return b to rk
        }
        if (superQ == null) {
            val p = (fn.correspondingPropertySymbol?.owner)
            if (p != null && g.isOutOfReach(p)) {
                op(Op.CALI, 'I', g.function(fn), b)
                return b to rk
            }
            if (fn.isInline && fn.body != null && fn.typeParameters.any { it.isReified })
                no("reified inline function ${fn.name} could not be inlined")
            val target: Any = if (other) g.callee(fn) else fn
            op(if (fn.isSuspend) Op.CALNS else Op.CALN, 'F', target, b)
            if (other && fn.isInline && peek != null) for (i in ps.indices) leaves(peek(i))
            if (fn.isSuspend) needSuspend(fn.name.asString())
            return b to rk
        }
        superCall(fn, superQ, b, 0, peek?.invoke(0))
        return b to rk
    }
    if (fn.hasAnnotation(CCALL) && ps.any { it.varargElementType != null })
        no("variadic C function ${fn.name}")
    // a library can have a function with such a name, too
    val special = fn.kotlinFqName.asString().takeIf { it in SPECIAL }?.substringAfterLast('.')
    if (special == "staticCFunction" || special == "typeOf")
        no("${fn.name} needs a compile-time argument")
    // copy of a data class: an omitted value is the one that the object has
    val kept = filler(fn, peek)
    val mask =
        args(fn, b, given(fn, targs, peek)) { i, dst, k ->
            arg(i, dst, k) || i > 0 && kept != null && fill(kept, ps[i], b, dst, k)
        }
    compact(ps, mask, b)
    if (superQ != null) {
        superCall(fn, superQ, b, mask, peek?.invoke(0))
        return b to rk
    }
    protectedMember(fn, if (ps.isEmpty()) null else peek?.invoke(0)?.type)?.let {
        if (mask != 0L) no("protected ${fn.name} with default arguments")
        native(it, b)
        return b to rk
    }
    if (special == "arrayOfNulls" && ps.size == 1) {
        newArr(b, b, 0, targs.single() ?: no("unknown type argument"))
        return b to 0
    }
    // the array of the arguments is already the result
    if (special == "arrayOf" && ps.size == 1 && mask == 0L) return b to 0
    val reif =
        if (
            fn.typeParameters.any { it.isReified } ||
                special in setOf("arrayOf", "emptyArray", "enumValues", "enumValueOf")
        )
            targs
                .map { it ?: no("unknown type argument") }
                .map { t ->
                    if (
                        special in setOf("arrayOf", "emptyArray") &&
                            t.classifierOrNull is IrClassSymbol
                    )
                        elementType(t).let { x ->
                            if (t.isMarkedNullable()) x.makeNullable() else x
                        }
                    else t
                }
        else emptyList()
    for (t in reif) {
        val c = t.classifierOrNull
        if (c is IrTypeParameterSymbol && special !in setOf("arrayOf", "emptyArray"))
            no("reified type parameter")
        if (c is IrClassSymbol && g.isInterp(c.owner))
            no("reified ${fn.name}<${c.owner.name}> with a class that only exists in the patch")
    }
    if (
        special in setOf("arrayOf", "emptyArray") &&
            (reif.any { it.classifierOrNull is IrTypeParameterSymbol })
    ) {
        if (special == "arrayOf") return b to 0
        if (special == "emptyArray") emit(Op.LDI, b, 0)
        emit(Op.NAR, b, b, 0)
        return b to 0
    }
    // JVM only: the inliner wants the default mask of inline composables as a constant, so the
    // constant becomes part of the thunk
    val consts =
        if (g.jvm && fn.isInline && peek != null)
            ps.indices
                .filter { ps[it].origin == IrDeclarationOrigin.MASK_FOR_DEFAULT_FUNCTION }
                .associateWith {
                    ((peek(it) as? IrConst)?.value as? Int)
                        ?: no("dynamic default mask for inline ${fn.name}")
                }
        else emptyMap()
    native(
        Native(
            "call:" +
                Keys.fn(fn) +
                mk(mask) +
                (if (consts.isEmpty()) ""
                else consts.entries.joinToString("", "#") { "${it.key}=${it.value};" }) +
                (if (reif.isEmpty()) "" else reif.joinToString(",", "<", ">") { Keys.tyFull(it) }),
            if (reif.any { it.classOrNull?.owner?.let { c -> g.isApp(c) } == true })
                reif
                    .firstNotNullOf { it.classOrNull?.owner?.takeIf { c -> g.isApp(c) } }
                    .outerFile()
            else null,
            "call",
            fn,
            mask,
            reif,
            suspend = fn.isSuspend || fn.kotlinFqName.asString() == COROCTX,
            extra = consts,
        ),
        b,
    )
    if (fn.isInline && peek != null) for (i in ps.indices) leaves(peek(i))
    return b to rk
}

/** An array only knows the class of its elements, and for arrays in it that of theirs. */
private fun FnGen.elementType(t: IrType): IrType {
    val inner = (t as IrSimpleType).arguments.singleOrNull() as? IrTypeProjection
    if (!t.isArray() || inner?.type?.classifierOrNull !is IrClassSymbol)
        return t.classOrNull!!.starProjectedType
    if (inner.variance == Variance.IN_VARIANCE) return t.classOrNull!!.typeWith(g.builtIns.anyType)
    return t.classOrNull!!.typeWith(elementType(inner.type))
}

internal fun FnGen.ctorCall(e: IrConstructorCall, w: Int): Int {
    val fn = e.symbol.owner
    val c = fn.parentAsClass
    val nm = c.name.asString()
    if (e.type.isPrimArray() && fn.parameters.size == 1 && !g.isApp(fn)) {
        val k = kindOf((e.type as IrSimpleType).let { primElem(nm) ?: no("array $nm") })
        val i = ev(e.arguments[0]!!)
        val r = d(w)
        emit(Op.NAR, r, i, k)
        return r
    }
    if (
        fn.parameters.size == 2 &&
            nm.endsWith("Array") &&
            c.parent.let { it is IrPackageFragment && it.packageFqName.asString() == "kotlin" }
    )
        g.templates["overdub$nm(Int,fn2)"]?.let {
            return inline(it, e, w)
        }
    // The library asks an object for its class to find the serializer; objects of patch classes
    // share bridge classes (inline/OverdubJson.kt)
    if (
        nm == "SealedClassSerializer" &&
            c.kotlinFqName.asString() == "kotlinx.serialization.SealedClassSerializer"
    )
        g.templates[
                "overdubSealed(String,KClass,Array,Array" +
                    (if (fn.parameters.size == 5) ",Array)" else ")")]
            ?.let {
                return inline(it, e, w)
            }
    return invoke(
            fn,
            List(e.typeArguments.size) { e.typeArguments[it]?.let { t -> subst(t) } },
            null,
            { e.arguments[it] },
            { i, dst, k ->
                val a = e.arguments[i]
                if (a != null) {
                    evTo(a, dst, k)
                    true
                } else false
            },
        )
        .first
}

/**
 * Fills consecutive argument registers, evaluates default values in place. Returns the mask of
 * omitted arguments.
 */
internal fun FnGen.args(
    fn: IrFunction,
    b: Int,
    types: Map<IrTypeParameterSymbol, IrType>,
    arg: (Int, Int, Int) -> Boolean,
): Long {
    val ps = fn.parameters
    if (ps.size > 63 && ps.any { it.defaultValue != null })
        no("function with default arguments and more than 63 parameters")
    var mask = 0L
    val saved = LinkedHashMap<Any, Any?>()
    for (i in ps.indices) {
        varargOf = ps[i].takeIf { it.varargElementType != null }
        if (!arg(i, b + i, kindOf(ps[i].type))) mask = mask or (1L shl i)
        varargOf = null
    }
    if (mask != 0L && (g.isApp(fn) || g.isOther(fn))) {
        for (i in ps.indices) {
            saved[ps[i].symbol] = vars[ps[i].symbol]
            vars[ps[i].symbol] = Loc(b + i, kindOf(ps[i].type), false)
        }
        for (i in ps.indices) if (mask and (1L shl i) != 0L) {
            val owner = g.defaultOwner(fn, i)
            val m = top
            if (owner != null && g.isOther(owner)) defaultOfOther(owner, i, ps, b, mask)
            else if (owner != null)
                fromElsewhere {
                    if (owner !== fn) bindInherited(owner, ps, b, saved)
                    val value = owner.parameters[i].defaultValue!!.expression
                    evTo(value, b + i, kindOf(ps[i].type))
                }
            else if (unsignedArray(ps[i].type) >= 0)
                emit(Op.MOVO, b + i, unsigned(unsignedArray(ps[i].type), emptyList()))
            else if (ps[i].varargElementType != null) emptyVararg(b + i, ps[i], types)
            else no("missing argument ${ps[i].name} of ${fn.name}")
            top = m
        }
        for ((s, v) in saved) if (v == null) vars.remove(s) else vars[s] = v
        return 0
    }
    return mask
}

/**
 * Whether [e] is a lambda for the parameter [i] of an inline function and calls suspend functions.
 */
private fun FnGen.suspends(fn: IrFunction, i: Int, e: IrExpression?): Boolean {
    return g.inlinesLambda(fn, i) && e != null && callsSuspend(e)
}

private fun FnGen.callsSuspend(e: IrExpression): Boolean {
    if (e is IrGetValue)
        return when (val l = vars[e.symbol]) {
            is SuspArg -> true
            is LamArg -> callsSuspend(l.e)
            else -> false
        }
    var found = false
    (e as? IrFunctionExpression)
        ?.function
        ?.body
        ?.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    if (!found) element.acceptChildrenVoid(this)
                }

                // these start on their own
                override fun visitClass(declaration: IrClass) = Unit

                override fun visitFunction(declaration: IrFunction) {
                    if (!declaration.isSusp) super.visitFunction(declaration)
                }

                // such a lambda can only be called or go on to another inline function
                override fun visitGetValue(expression: IrGetValue) {
                    found = found || callsSuspend(expression)
                }

                override fun visitCall(expression: IrCall) {
                    val f = expression.symbol.owner
                    found = found || f.isSuspend || f.kotlinFqName.asString() == COROCTX
                    super.visitCall(expression)
                }
            }
        )
    return found
}

/** Calls the version of [fn] for lambdas that suspend, see [Gen.suspending]. */
private fun FnGen.suspendingCall(
    fn: IrFunction,
    targs: List<IrType?>,
    b: Int,
    peek: (Int) -> IrExpression?,
    arg: (Int, Int, Int) -> Boolean,
) {
    needSuspend(fn.name.asString())
    // stops here if that module does not know the function
    if (g.isOther(fn)) g.others.function(fn)
    args(fn, b, given(fn, targs, peek)) { i, dst, k ->
        if (!g.inlinesLambda(fn, i)) return@args arg(i, dst, k)
        val e = peek(i)
        val given = (e as? IrGetValue)?.let { vars[it.symbol] }
        if (given is SuspArg) emit(Op.MOVO, dst, given.reg)
        else if (given is LamArg) lambda(given.e, dst, true)
        else if (e is IrFunctionExpression) lambda(e, dst, true)
        else {
            // This version calls all of them as lambdas that can suspend. Others cannot be called
            // like that, and what the other module has as a default value is one of those.
            val name = fn.parameters[i].name
            no(
                "${fn.name} is in another module and gets a lambda that suspends. Then '$name' " +
                    "has to be a lambda in the call as well, such as $name = { … }"
            )
        }
        true
    }
    op(Op.CALIS, 'I', g.suspending(fn), b)
    for (i in fn.parameters.indices) leaves(peek(i))
}

/** A default value that an override inherits uses the parameters of [owner]. */
private fun FnGen.bindInherited(
    owner: IrFunction,
    ps: List<IrValueParameter>,
    b: Int,
    saved: MutableMap<Any, Any?>,
) {
    for ((j, p) in owner.parameters.withIndex()) {
        val k = kindOf(p.type)
        val given = kindOf(ps[j].type)
        // `T` of the base can be an `Int` here
        val at = if (k == given) b + j else tmp().also { conv(b + j, given, it, k) }
        if (p.symbol !in saved) saved[p.symbol] = vars[p.symbol]
        vars[p.symbol] = Loc(at, k, false)
    }
}

/** Lets the module of [owner] compute the argument [i] that is left out. */
private fun FnGen.defaultOfOther(
    owner: IrFunction,
    i: Int,
    ps: List<IrValueParameter>,
    b: Int,
    omitted: Long,
) {
    if (g.others.default(owner, i) == null)
        no("the default value of ${ps[i].name} in ${Keys.fn(owner)} is not known")
    val value = g.defaultFn(owner, i)
    val c = alloc(ps.size)
    // it can only use the parameters in front of it
    val isGiven = { j: Int -> j < i || omitted and (1L shl j) == 0L }
    for (j in ps.indices) if (isGiven(j)) conv(b + j, kindOf(ps[j].type), c + j, value.pk[j])
    op(Op.CALI, 'I', value, c, isGiven)
    conv(c, value.ret, b + i, kindOf(ps[i].type))
}

/** `values()`, `valueOf()` and `entries`, which the compiler adds to every enum class. */
private fun isOfEnum(f: IrSimpleFunction) =
    f.dispatchReceiverParameter == null &&
        f.name.asString() in setOf("values", "valueOf", "<get-entries>")

/**
 * The interpreter does not know the type arguments that such a function asks for. So this calls
 * native code with exactly these, which contains a copy of the function as the app has it.
 */
private fun FnGen.reifiedOfOther(
    fn: IrSimpleFunction,
    targs: List<IrType?>,
    b: Int,
    peek: ((Int) -> IrExpression?)?,
    arg: (Int, Int, Int) -> Boolean,
): Int {
    val content = g.others.function(fn).content
    if (!g.others.isUnchanged(fn))
        no(
            "${fn.name} with a reified type is in another module and has changed. " +
                "Keep ${fn.name} in '${g.others.moduleOf(fn)}' unchanged and edit the caller, or ship a new store build"
        )
    val types = targs.map { it ?: no("unknown type argument") }
    for (t in types) {
        val c = t.classifierOrNull
        if (c is IrTypeParameterSymbol) no("reified type parameter")
        if (c is IrClassSymbol && g.isInterp(c.owner))
            no("reified ${fn.name}<${c.owner.name}> with a class that only exists in the patch")
    }
    args(fn, b, given(fn, targs, peek), arg)
    f.copied[Keys.fn(fn)] = content
    val file = types.firstNotNullOfOrNull { t ->
        t.classOrNull?.owner?.takeIf { g.isApp(it) }?.outerFile()
    }
    native(
        Native(
            "call:" + Keys.fn(fn) + types.joinToString(",", "<", ">") { Keys.tyFull(it) },
            file,
            "call",
            fn,
            targs = types,
            suspend = fn.isSuspend,
        ),
        b,
    )
    if (peek != null) for (i in fn.parameters.indices) leaves(peek(i))
    return b
}

/** The declaration outside of any code that contains [x]. */
internal fun FnGen.root(x: Any?): Any? {
    var d = x as? IrDeclaration ?: return x
    if (d is IrProperty) d = d.backingField ?: return d
    var r: IrDeclaration = d
    var p: Any? = d.parent
    while (p is IrDeclaration) {
        if (p is IrFunction || p is IrField || p is IrAnonymousInitializer) r = p
        p = p.parent
    }
    return r
}

/** An anonymous class of another declaration whose objects the installed app may have created. */
internal fun FnGen.foreign(c: IrClass): Boolean {
    val r = root(c)
    var x: FnGen = this
    while (x.parent != null) x = x.parent!!
    val me = root(x.node)
    if (r === me || me !is IrDeclaration || r is IrFunction && r.isInline) return false
    if (r is IrDeclaration && g.moved?.invoke(r) == true) return false
    if (cls?.ir?.let { root(it) } === r) return false
    // the constructor creates the objects of the initializers itself
    if (me is IrConstructor && (r as? IrDeclaration)?.parent === me.parent) return false
    val pr = (r as? IrField)?.correspondingPropertySymbol?.owner
    if (pr != null && pr in g.newProps) return false
    return (r as? IrDeclaration)?.parentClassOrNull?.let { !g.isInterp(it) } ?: true
}

/**
 * Native inline functions such as runCatching may swallow the exception that carries a `return` out
 * of [e]: look after the call and leave then.
 */
internal fun FnGen.leaves(e: IrExpression?) {
    val fn = (e as? IrFunctionExpression)?.function ?: return
    for (s in g.an.free[fn].orEmpty()) if (s is Token) emit(Op.CHN, (lookup(s) as Loc).reg)
}

/**
 * The class whose properties have the values that this call of a library function omits. Null when
 * the library fills them in, for which the app needs a native function for exactly this
 * combination.
 */
internal fun FnGen.filler(fn: IrFunction, peek: ((Int) -> IrExpression?)?): IrClass? {
    val c = fn.parentClassOrNull
    if (c == null || !fn.hasDefaultsInProperties()) return null
    if (c.isData && fn !is IrConstructor) return c.takeUnless { g.isOther(it) }
    val offered = g.offered
    if (offered == null || peek == null || g.isApp(fn) || g.isOther(fn)) return null
    val ps = fn.parameters
    val key = (if (fn is IrConstructor) "new:" else "call:") + Keys.fn(fn)
    val omitted =
        ps.indices.filter {
            ps[it].kind != IrParameterKind.DispatchReceiver && peek(it) == null
        }
    fun mask(l: Iterable<Int>) = l.fold(0L) { m, i -> m or (1L shl i) }
    if (
        omitted.isEmpty() ||
            offered(key + mk(mask(omitted))) ||
            fn is IrConstructor && !offered(key + mk(mask(ps.indices))) ||
            omitted.any { i ->
                val p = c.properties.firstOrNull { it.name == ps[i].name }?.getter
                p == null || Keys.tyFull(p.returnType) != Keys.tyFull(ps[i].type)
            }
    )
        return null
    return c
}

/** Puts what [from] has for the parameter [p] into [dst]. */
internal fun FnGen.fill(c: IrClass, p: IrValueParameter, from: Int, dst: Int, k: Int): Boolean {
    val getter = c.properties.firstOrNull { it.name == p.name }?.getter
    if (getter?.visibility != DescriptorVisibilities.PUBLIC) return false
    val (r, rk) =
        invoke(getter, emptyList(), null, null) { _, d, _ ->
            emit(Op.MOVO, d, from)
            true
        }
    conv(r, rk, dst, k)
    return true
}

internal fun FnGen.mk(m: Long) = if (m == 0L) "" else "-" + m.toString(16)

internal fun FnGen.compact(ps: List<IrValueParameter>, mask: Long, b: Int) {
    if (mask == 0L) return
    var j = 0
    for (i in ps.indices) if (mask and (1L shl i) == 0L) {
        if (i != j) conv(b + i, kindOf(ps[i].type), b + j, kindOf(ps[i].type))
        j++
    }
}

/**
 * JVM: only code inside a subclass may use a protected member of a library class, and thunks live
 * outside. Returns a thunk that goes through an accessor in the subclass, or null when the member
 * needs none.
 */
internal fun FnGen.protectedMember(d: IrDeclaration, recv: IrType?, set: Boolean = false): Native? {
    val v = (d as IrDeclarationWithVisibility).visibility.name
    if (!g.jvm || g.isApp(d) || g.isOther(d) || !v.startsWith("protected")) return null
    if (v == "protected_static") no("protected static member of a Java class")
    val owner = d.parentAsClass
    val key = if (d is IrFunction) Keys.fn(d) else Keys.fld(d as IrField) + if (set) "=" else ""
    var c =
        recv?.classOrNull?.owner?.takeIf {
            (g.isApp(it) || g.isOther(it)) && it.isSubclassOf(owner)
        }
    var x: IrDeclaration? = cls?.ir ?: node as? IrDeclaration
    while (c == null && x != null) {
        c = (x as? IrClass)?.takeIf { it.isSubclassOf(owner) }
        x = x.parent as? IrDeclaration
    }
    if (c == null) no("protected member $key outside of a subclass")
    val susp = d is IrFunction && d.isSuspend
    val mask = if (set) 1L else 0L
    if (!g.isInterp(c))
        return Native(
            "prot:" + Keys.cls(c) + "." + key,
            c.outerFile(),
            "protA",
            d,
            mask,
            suspend = susp,
            extra = c,
        )
    val gc = g.cls(c, curT, curInst)
    val nb = gc.nativeBridge ?: no("protected member $key")
    return protectedOfBridge(nb, g.bridgeInfo[nb]?.let { appFileOf(it) }, d, set, gc.bridgeOwner)
}

internal fun FnGen.superCall(
    fn: IrSimpleFunction,
    sq: IrClassSymbol,
    b: Int,
    mask: Long,
    recv: IrExpression?,
) {
    val rc = (recv as? IrGetValue)?.type?.classOrNull?.owner
    if (mask != 0L) no("super call with default arguments")
    val c = cls
    if (c != null) {
        if (rc != null && c.ir != null && rc !== c.ir) no("super@${rc.name} inside a patch class")
        val root = c.nativeBridge?.let { g.bridgeInfo[it] }?.first
        val isText = g.jvm && root?.isThrowable() == true && fn.name.asString() == "toString"
        if (fn.parentAsClass.isAny() && !isText) {
            native(
                rtn(
                    when (fn.name.asString()) {
                        "hashCode" -> "identityHash"
                        "toString" -> "identityString"
                        else -> "identityEquals"
                    }
                ),
                b,
            )
            return
        }
        native(
            Native(
                "super:" + c.nativeBridge + "." + Keys.fn(fn),
                appFileOf(g.bridgeInfo[c.nativeBridge]!!),
                "superB",
                fn,
                sup = sq,
                suspend = fn.isSuspend,
                extra = c.nativeBridge,
                owner = c.bridgeOwner,
            ),
            b,
        )
    } else {
        var pc = (node as? IrFunction)?.parentClassOrNull ?: no("super call outside class")
        while (pc.superTypes.none { it.classOrNull == sq } || (rc != null && pc !== rc)) pc =
            pc.parentClassOrNull ?: no("super call outside class") // super@Outer.f()
        native(
            Native(
                "super:" + Keys.cls(pc) + "." + Keys.fn(fn),
                pc.outerFile(),
                "superA",
                fn,
                sup = sq,
                suspend = fn.isSuspend,
                extra = pc,
            ),
            b,
        )
    }
}

/**
 * Tail call of a `tailrec` function: new argument values into the parameter registers, back to the
 * start.
 */
internal fun FnGen.tailCall(e: IrCall): Pair<Int, Int> {
    val ps = tailFn!!.parameters
    val ts =
        ps.indices.map { i ->
            e.arguments[i]?.let { a ->
                val t = tmp()
                evTo(a, t, kindOf(ps[i].type))
                t
            }
        }
    fun loc(i: Int) = vars[ps[i].symbol] as Loc
    for (i in ps.indices) ts[i]?.let { conv(it, loc(i).k, loc(i).reg, loc(i).k) }
    for (i in ps.indices) if (ts[i] == null)
        evTo(
            g.defaultOf(tailFn!!, i) ?: no("missing argument in tail call"),
            loc(i).reg,
            loc(i).k,
        )
    jmp(tailTop)
    return tmp() to kindOf(e.type)
}

internal fun FnGen.isFn(c: IrClass) =
    c.kotlinFqName.asString().let {
        it.startsWith("kotlin.Function") ||
            it.startsWith("kotlin.coroutines.SuspendFunction") ||
            it.startsWith("kotlin.reflect.KFunction") ||
            it.startsWith("kotlin.reflect.KSuspendFunction")
    } && c.name.asString().last().isDigit()

internal fun FnGen.tokenIf(t: IrSimpleFunction) {
    if (t in g.an.nlrNodes) no("non-local return inside an inlined body of ${t.name}")
}

// ---- inlining
private fun FnGen.inline(t: IrSimpleFunction, e: IrFunctionAccessExpression, w: Int): Int {
    val rk = kindOf(e.type)
    val res = tmp()
    g.analyze(t, t)
    val saved = LinkedHashMap(vars)
    val sT = curT
    val sI = curInst
    val binds = ArrayList<Pair<Any, Any>>()
    val nt = LinkedHashMap<IrTypeParameterSymbol, IrType>()
    for ((i, p) in t.typeParameters.withIndex()) e.typeArguments.getOrNull(i)?.let {
        nt[p.symbol] = subst(it)
    }
    for ((i, p) in
        t.parameters.withIndex().sortedBy { if (e.arguments[it.index] != null) 0 else 1 }) {
        val a = e.arguments[i] // defaults run after all given arguments
        noRealEnumInlined(t, p, p.type.substitute(nt), a)
        if (g.inlinableParam(t, i)) {
            if (a is IrFunctionExpression) {
                binds.add(p.symbol to LamArg(a, saved, sT, source))
                continue
            }
            if (a is IrGetValue && vars[a.symbol].let { it is LamArg || it is SuspArg }) {
                binds.add(p.symbol to vars[a.symbol]!!)
                continue
            }
        }
        val k = kindOf(p.type)
        val r = tmp()
        varargOf = p.takeIf { it.varargElementType != null }
        if (a != null) evTo(a, r, k)
        else if (p.defaultValue != null) {
            for ((s, l) in binds) vars[s] = l
            if (p.defaultValue!!.expression is IrFunctionExpression && g.inlinableParam(t, i)) {
                binds.add(
                    p.symbol to
                        LamArg(
                            p.defaultValue!!.expression as IrFunctionExpression,
                            LinkedHashMap(vars),
                            nt,
                            null,
                        )
                )
                continue
            }
            fromElsewhere { evTo(p.defaultValue!!.expression, r, k) }
        } else if (p.varargElementType != null) {
            emptyVararg(r, p, nt + ofReceiver(t, e.dispatchReceiver?.type?.let(::subst)))
        } else no("inline argument missing")
        binds.add(
            p.symbol to
                (if (p.symbol in g.an.refs) {
                    val q = tmp()
                    emit(Op.NREF, q)
                    emit(if (k == 0) Op.RSO else Op.RSP, q, r)
                    Loc(q, k, true)
                } else Loc(r, k, false))
        )
    }
    for ((s, l) in binds) vars[s] = l
    curT = sT + nt
    curInst = Any()
    val end = Label()
    val old = targets[t.symbol]
    targets[t.symbol] = Target(if (e.type.isUnit()) -1 else res, rk, end, tries.size, true)
    tokenIf(t)
    fromElsewhere {
        when (val b = t.body!!) {
            is IrBlockBody -> for (s in b.statements) stmt(s)
            is IrExpressionBody ->
                if (e.type.isUnit()) effect(b.expression) else evTo(b.expression, res, rk)
            else -> no("inline body")
        }
    }
    mark(end)
    if (old == null) targets.remove(t.symbol) else targets[t.symbol] = old
    vars = saved
    curT = sT
    curInst = sI
    if (e.type.isUnit()) emit(Op.UNT, res)
    top = maxOf(top, res + 1)
    return res
}

internal fun FnGen.inlineLambda(l: LamArg, args: List<IrExpression>, w: Int, rk: Int): Int {
    val fn = l.e.function
    val res = tmp()
    val regs = args.mapIndexed { i, a ->
        noRealEnum("a lambda", fn.parameters[i].type, a)
        val k = kindOf(fn.parameters[i].type)
        val r = tmp()
        evTo(a, r, k)
        r to k
    }
    val saved = vars
    val sT = curT
    val sI = curInst
    vars = LinkedHashMap(l.vars)
    curT = l.tsub
    val file = source
    val line = f.line
    source = l.source
    for ((i, p) in fn.parameters.withIndex()) vars[p.symbol] =
        if (p.symbol in g.an.refs) {
            val q = tmp()
            emit(Op.NREF, q)
            emit(if (regs[i].second == 0) Op.RSO else Op.RSP, q, regs[i].first)
            Loc(q, regs[i].second, true)
        } else Loc(regs[i].first, regs[i].second, false)
    val end = Label()
    val old = targets[fn.symbol]
    val unit = fn.returnType.isUnit()
    targets[fn.symbol] = Target(if (unit) -1 else res, rk, end, tries.size, true)
    for (s in (fn.body as IrBlockBody).statements) stmt(s)
    source = file
    f.line = line
    mark(end)
    if (old == null) targets.remove(fn.symbol) else targets[fn.symbol] = old
    vars = saved
    curT = sT
    curInst = sI
    if (unit && rk == 0) emit(Op.UNT, res)
    return res
}

/** Access to a protected library member of a patch class, through its bridge class. */
fun protectedOfBridge(
    bridge: String,
    file: IrFile?,
    d: IrDeclaration,
    set: Boolean,
    owner: String? = null,
) =
    Native(
        "prot:" +
            bridge +
            "." +
            if (d is IrFunction) Keys.fn(d) else Keys.fld(d as IrField) + if (set) "=" else "",
        file,
        "protB",
        d,
        if (set) 1 else 0,
        suspend = d is IrFunction && d.isSuspend,
        extra = bridge,
        owner = owner,
    )
