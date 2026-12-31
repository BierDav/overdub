@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.Callee
import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Unsupported
import at.quickme.overdub.compiler.codegen.args
import at.quickme.overdub.compiler.codegen.create
import at.quickme.overdub.compiler.codegen.ctor
import at.quickme.overdub.compiler.codegen.isDefaultAccessor
import at.quickme.overdub.compiler.codegen.isInsideCode
import at.quickme.overdub.compiler.codegen.isSusp
import at.quickme.overdub.compiler.codegen.kindOf
import at.quickme.overdub.compiler.codegen.real
import at.quickme.overdub.compiler.parts.OtherEffect
import at.quickme.overdub.compiler.parts.OtherFunction
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

/**
 * What a comparison of bytecode alone does not see: changes inside code that cannot be translated,
 * and the order and the effects of initializers. Both are written to the manifest, so that the
 * patch build can refuse instead of leaving a change out.
 */
class Safety(val g: Gen, val constKey: (IrFunction) -> String) {
    // ---- text of code without bytecode
    private val clean = HashSet<Any>()

    /** Reason why some code reachable from [f] has no bytecode, or null. */
    fun bad(f: GFn): String? {
        val seen = HashSet<Any>()
        fun fn(x: GFn): String? {
            if (x in clean || !seen.add(x)) return null
            x.bad?.let {
                return it
            }
            x.ext?.let {
                return g.others.content(it.name)?.bad
            }
            fun cl(c: GCls): String? {
                if (c in clean || !seen.add(c)) return null
                for (m in c.methods.values + c.bridge.values) fn(m)?.let {
                    return it
                }
                for (s in listOfNotNull(c.sup) + c.ifaces) cl(s)?.let {
                    return it
                }
                return null
            }
            for (y in x.fixes) (when (y.kind) {
                    'I' -> fn(y.v as GFn)
                    'C' -> cl(y.v as GCls)
                    'V' -> (y.v as GStatic).init?.let { fn(it) }
                    'F' -> {
                        val t = y.v
                        if (t is Callee) {
                            if (t.inline) g.others.content("fn:" + t.key)?.bad else null
                        } else if (t is IrFunction && t.isInline && t.body != null) {
                            try {
                                fn(g.function(t).also { g.drain() })
                            } catch (e: Unsupported) {
                                e.message ?: "unsupported"
                            }
                        } else null
                    }
                    else -> null
                })
                ?.let {
                    return it
                }
            return null
        }
        val r = fn(f)
        if (r == null) clean.addAll(seen)
        return r
    }

    /**
     * The IR as text with everything that is compiled into this place from elsewhere: bodies of
     * inline functions, omitted default arguments, constants. Replaced classes are marked by their
     * key.
     */
    fun text(e: IrElement?, seen: HashSet<Any> = HashSet()): String {
        if (e == null) return ""
        val sb = StringBuilder()
        val noise = HashSet<String>()
        val ref = java.util.TreeSet<String>()
        fun ty(t: IrType?) {
            if (t !is IrSimpleType) return
            (t.classifier as? IrClassSymbol)?.owner?.let { c ->
                if (g.isApp(c) && !c.isInsideCode() || g.isOther(c)) ref.add(Keys.cls(c))
            }
            for (a in t.arguments) ty((a as? IrTypeProjection)?.type)
        }
        val more = ArrayList<IrElement>()
        e.acceptVoid(
            object : IrVisitorVoid() {
                override fun visitElement(element: IrElement) {
                    element.acceptChildrenVoid(this)
                }

                override fun visitExpression(expression: IrExpression) {
                    ty(expression.type)
                    super.visitExpression(expression)
                }

                override fun visitTypeOperator(expression: IrTypeOperatorCall) {
                    ty(expression.typeOperand)
                    super.visitTypeOperator(expression)
                }

                override fun visitClassReference(expression: IrClassReference) {
                    ty(expression.classType)
                    super.visitClassReference(expression)
                }

                override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                    val f = expression.symbol.owner.let { (it as? IrSimpleFunction)?.real() ?: it }
                    if (f.name.asString() in noiseCalls) {
                        expression.acceptVoid(
                            object : IrVisitorVoid() {
                                override fun visitElement(element: IrElement) {
                                    element.acceptChildrenVoid(this)
                                }

                                override fun visitConst(expression: IrConst) {
                                    (expression.value as? String)?.let { noise.add(it) }
                                }
                            }
                        )
                        return
                    }
                    if (g.isApp(f)) {
                        f.parentClassOrNull?.let { if (!it.isInsideCode()) ref.add(Keys.cls(it)) }
                        if (
                            g.extended[f.parent]?.let { f !in it.entered } == true &&
                                f is IrConstructor
                        )
                            ref.add("new " + Keys.fn(f)) // native code cannot create it
                        ref.add(constKey(f))
                        (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner?.let { p ->
                            if (g.isOutOfReach(p)) ref.add("new " + Keys.prop(p))
                        }
                        if (f.isInline && f.body != null && seen.add(f)) more.add(f.body!!)
                        for (i in f.parameters.indices) if (
                            expression.arguments.getOrNull(i) == null
                        )
                            g.defaultOf(f, i)?.let { if (seen.add(it)) more.add(it) }
                    }
                    home(f)
                    if (g.isOther(f)) ref.addAll(ofOther(f, expression))
                    super.visitFunctionAccess(expression)
                }

                override fun visitCallableReference(expression: IrCallableReference<*>) {
                    (expression.symbol.owner as? IrDeclaration)?.let(::home)
                    super.visitCallableReference(expression)
                }

                /** Otherwise the text looks the same when a function is in another module. */
                private fun home(d: IrDeclaration) {
                    if (d is IrDeclarationWithName && d.parent.let { it is IrPackageFragment })
                        if (!g.isApp(d)) ref.add(Keys.parent(d) + d.name)
                }
            }
        )
        sb.append(
            e.dump()
                .lineSequence()
                // Compose writes the place in the file next to every composable lambda
                .filterNot { "FunctionKeyMeta(" in it }
                .filter { l ->
                    noise.isEmpty() || !l.contains("CONST String") || noise.none { l.contains(it) }
                }
                .joinToString("\n")
        )
        sb.append(ref)
        for (m in more) sb.append(text(m, seen))
        return sb.toString()
    }

    /** What the native code of a call of [f] contains of its module or relies on. */
    private fun ofOther(f: IrFunction, call: IrFunctionAccessExpression): List<String> = buildList {
        f.parentClassOrNull?.let { add(Keys.cls(it)) }
        val known = g.others.find(f)
        if (known == null) add(g.others.around(f))
        else {
            add(known.sig)
            if (f.isInline) add("inline " + Keys.fn(f) + known.content)
        }
        for (i in f.parameters.indices) if (call.arguments.getOrNull(i) == null) {
            val owner = g.defaultOwner(f, i) ?: continue
            if (g.isOther(owner))
                add("default $i " + (g.others.default(owner, i)?.content ?: g.others.around(owner)))
        }
    }

    private val noiseCalls =
        setOf("sourceInformation", "sourceInformationMarkerStart", "traceEventStart")

    // ---- initializers
    /**
     * Effects of an initializer. impure = the moment at which it runs matters (null if not); reads
     * = static values of the app it depends on.
     */
    class Eff {
        /** Why the value depends on when it is computed. */
        var impure: String? = null

        /** Computing it may also change something, not only read the clock or a variable. */
        var acts = false
        val reads = LinkedHashSet<IrProperty>()

        /** Functions evaluated while computing this value, including calls inside helpers. */
        val calls = HashSet<IrFunction>()
        val defaultsOfOthers = HashSet<String>()

        /** The same for properties of other modules, by name. */
        val readsOfOthers = LinkedHashSet<String>()

        fun bad(s: String) {
            if (impure == null) impure = s
            acts = true
        }

        fun varies(s: String) {
            if (impure == null) impure = s
        }
    }

    private val memo = HashMap<IrElement, Eff>()

    fun effect(e: IrElement): Eff =
        memo.getOrPut(e) { Eff().also { E(it, HashSet(), HashSet()).run(e) } }

    /**
     * What a call of [f] means for an initializer in another module. It is told once for all calls,
     * so each argument counts as an object that others can change.
     */
    internal fun effectForOthers(f: IrFunction): OtherEffect =
        forOthers(f.parameters) {
            val p = (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
            // Whoever calls it knows whether somebody else has the object.
            if (p != null && p.isPlainSetter(f) && !p.isStat()) r.varies("sets ${p.name}")
            else entered(f)
        }

    private fun IrProperty.isPlainSetter(f: IrFunction) =
        f === setter && (f as IrSimpleFunction).isDefaultAccessor()

    /** The same for [e], the default value of one of [parameters]. */
    internal fun effectForOthers(e: IrElement, parameters: List<IrValueParameter>): OtherEffect =
        forOthers(parameters) { run(e) }

    /** The same for the first use of an `object`. */
    internal fun effectOfObject(c: IrClass): OtherEffect = forOthers(emptyList()) { objectInit(c) }

    private fun forOthers(shared: List<IrValueParameter>, run: E.() -> Unit): OtherEffect {
        val r = Eff()
        E(r, HashSet(), shared.mapTo(HashSet<IrSymbol>()) { it.symbol }, limit = 200).run()
        return OtherEffect(
            r.impure,
            r.acts,
            r.reads.mapTo(LinkedHashSet()) { Keys.forAll(Keys.prop(it)) } + r.readsOfOthers,
        )
    }

    /** @param limit after so many functions the answer is "it may do anything" */
    private inner class E(
        val r: Eff,
        val seen: HashSet<Any>,
        val shared: HashSet<IrSymbol>,
        val limit: Int = Int.MAX_VALUE,
    ) : IrVisitorVoid() {
        fun run(e: IrElement) = e.acceptVoid(this)

        /** Objects that start right now. What they do to themselves is no effect. */
        private val starting = HashSet<IrClass>()

        /** Variables and parameters with an object that comes from another module. */
        private val foreign = HashSet<IrSymbol>()

        /** @param isNew whether nobody else has the object of this member */
        fun entered(f: IrFunction, isNew: Boolean = false) {
            r.calls.add(f)
            if (!isNew) f.dispatchReceiverParameter?.let { shared.add(it.symbol) }
            val p = (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
            if (p != null && p.isStat() && !p.isDelegated) read(p)
            else if (p?.isVar == true) r.varies("reads the variable ${p.name}")
            if (f is IrConstructor) ctor(f.parentAsClass, emptyList())
            else if (f.isSusp || f.parameters.any { it.name.asString() == "\$composer" })
                return r.bad("calls ${f.name}")
            if (f is IrSimpleFunction && f.isDefaultAccessor()) {
                if (p?.isPlainSetter(f) == true) sets(p, isNew)
                return
            }
            if (f.body == null) r.bad("calls ${f.name}") else run(f.body!!)
        }

        /** Another module has told what this does. */
        private fun other(name: Any, x: OtherFunction?) {
            val e = x?.effect ?: return r.bad("uses $name")
            r.readsOfOthers.addAll(e.reads)
            if (e.acts) r.bad(e.why ?: "uses $name") else e.why?.let(r::varies)
        }

        private fun other(f: IrFunction, arguments: List<IrExpression?>) {
            r.calls.add(f)
            val p = (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
            val receiver = f.dispatchReceiverParameter?.let { arguments[it.indexInParameters] }
            if (p != null && f === p.setter && receiver != null && !isNew(receiver))
                r.bad("sets ${p.name}")
            other(f.name, g.others.find(f))
            for (i in f.parameters.indices) if (arguments.getOrNull(i) == null) {
                val owner = g.defaultOwner(f, i) ?: continue
                if (g.isOther(owner)) {
                    r.defaultsOfOthers.add("default:${Keys.fn(owner)}#$i")
                    other(f.name, g.others.default(owner, i))
                }
            }
        }

        override fun visitElement(element: IrElement) {
            if (seen.size > limit) r.bad("calls many functions")
            if (!r.acts) element.acceptChildrenVoid(this)
        }

        override fun visitFunction(declaration: IrFunction) = Unit

        override fun visitClass(declaration: IrClass) = Unit

        // runs later, if at all, see [runsNow]
        override fun visitFunctionExpression(expression: IrFunctionExpression) = Unit

        override fun visitFunctionReference(expression: IrFunctionReference) {
            for (a in expression.arguments) a?.acceptVoid(this)
        }

        override fun visitPropertyReference(expression: IrPropertyReference) {
            for (a in expression.arguments) a?.acceptVoid(this)
        }

        override fun visitRichFunctionReference(expression: IrRichFunctionReference) {
            for (a in expression.boundValues) a.acceptVoid(this)
        }

        override fun visitRichPropertyReference(expression: IrRichPropertyReference) {
            for (a in expression.boundValues) a.acceptVoid(this)
        }

        override fun visitVariable(declaration: IrVariable) {
            declaration.initializer?.let { hold(declaration.symbol, listOf(it)) }
            super.visitVariable(declaration)
        }

        override fun visitGetField(expression: IrGetField) {
            expression.symbol.owner.correspondingPropertySymbol?.owner?.let {
                if (it.isStat()) read(it)
            }
            super.visitGetField(expression)
        }

        override fun visitSetField(expression: IrSetField) {
            val f = expression.symbol.owner
            // The getter only keeps the lambda that it makes.
            if (f.parentClassOrNull?.holdsMovedLambdas() == true)
                return super.visitSetField(expression)
            val isNew = expression.receiver?.let(::isNew) == true
            f.correspondingPropertySymbol?.owner?.let { sets(it, isNew) }
                ?: if (!isNew) r.bad("sets ${f.name}") else Unit
            super.visitSetField(expression)
        }

        override fun visitStringConcatenation(expression: IrStringConcatenation) {
            if (expression.arguments.any { isShared(it) }) r.varies("reads a value that can change")
            super.visitStringConcatenation(expression)
        }

        override fun visitGetObjectValue(expression: IrGetObjectValue) {
            val c = expression.symbol.owner
            if (g.isApp(c)) objectInit(c)
            else if (g.isOther(c)) other(c.name, g.others.obj(c))
            else {
                val n = c.kotlinFqName.asString()
                if (impureObjects.any { n.startsWith(it) }) r.varies("uses $n")
            }
        }

        fun objectInit(c: IrClass) {
            if (!seen.add(c)) return
            starting.add(c)
            ctor(c, emptyList())
            starting.remove(c)
        }

        private fun sets(p: IrProperty, isNew: Boolean) {
            val isOwn = if (p.isStat()) p.parent in starting else isNew
            if (!isOwn) r.bad("sets ${p.name}")
        }

        /** Whether only this start value has the object, so that nobody sees how it changes. */
        private fun isNew(e: IrExpression) = !isShared(e) && !isForeign(e)

        private fun hold(variable: IrSymbol, values: List<IrExpression?>) {
            if (values.any { it != null && isShared(it) }) shared.add(variable)
            if (values.any { it != null && isForeign(it) }) foreign.add(variable)
        }

        /** Another module may still have it. It does not say what its functions return. */
        private fun isForeign(e: IrExpression): Boolean =
            when (e) {
                is IrGetValue -> e.symbol in foreign
                is IrTypeOperatorCall -> isForeign(e.argument)
                is IrCall ->
                    g.isOther(e.symbol.owner.real()) ||
                        e.arguments.any { it != null && isForeign(it) }
                is IrWhen -> e.branches.any { isForeign(it.result) }
                is IrContainerExpression ->
                    (e.statements.lastOrNull() as? IrExpression)?.let(::isForeign) == true
                else -> false
            }

        private val returning = HashMap<IrFunction, Boolean>()

        /** Whether [f] may return an object that others have as well. */
        private fun returnsShared(f: IrSimpleFunction): Boolean {
            returning[f]?.let {
                return it
            }
            // it calls itself: the other results decide
            returning[f] = false
            var found = f.body == null
            fun look(e: IrExpression) {
                if (!isNew(e)) found = true
            }
            (f.body as? IrExpressionBody)?.let { look(it.expression) }
            f.body?.acceptVoid(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) = element.acceptChildrenVoid(this)

                    override fun visitReturn(expression: IrReturn) {
                        if (expression.returnTargetSymbol == f.symbol) look(expression.value)
                        super.visitReturn(expression)
                    }
                }
            )
            returning[f] = found
            return found
        }

        private fun read(p: IrProperty) {
            r.reads.add(p)
            if (p.isVar) r.varies("reads the variable ${p.name}")
        }

        fun IrProperty.isStat() =
            g.isApp(this) && (parent is IrFile || (parent as? IrClass)?.kind == ClassKind.OBJECT)

        private fun ctor(c: IrClass, args: List<Pair<IrValueParameter, Boolean>>) {
            for ((p, s) in args) if (s) shared.add(p.symbol)
            for (d in c.declarations) when (d) {
                is IrProperty -> d.backingField?.initializer?.expression?.acceptVoid(this)
                is IrField -> d.initializer?.expression?.acceptVoid(this)
                is IrAnonymousInitializer -> d.body.acceptVoid(this)
                else -> {}
            }
        }

        override fun visitConstructorCall(expression: IrConstructorCall) {
            create(expression)
        }

        override fun visitDelegatingConstructorCall(expression: IrDelegatingConstructorCall) {
            create(expression)
        }

        override fun visitEnumConstructorCall(expression: IrEnumConstructorCall) {
            create(expression)
        }

        private fun create(e: IrFunctionAccessExpression) {
            e.acceptChildrenVoid(this)
            val k = e.symbol.owner as IrConstructor
            val c = k.parentAsClass
            if (g.isApp(k)) {
                r.calls.add(k)
                if (!seen.add(k)) return
                val a =
                    k.parameters.mapIndexed { i, p ->
                        p to (e.arguments.getOrNull(i)?.let { isShared(it) } == true)
                    }
                for (i in k.parameters.indices) if (e.arguments.getOrNull(i) == null)
                    k.parameters[i].defaultValue?.expression?.acceptVoid(this)
                ctor(c, a)
                k.body?.acceptVoid(this)
            } else if (g.isOther(k)) other(k, e.arguments)
            else if (!c.isData && !libOk(c.kotlinFqName.asString()))
                r.bad("creates ${c.kotlinFqName}")
        }

        override fun visitCall(expression: IrCall) {
            if (r.acts) return
            val f = expression.symbol.owner.real()
            val p = f.correspondingPropertySymbol?.owner
            val a = expression.arguments
            for ((i, x) in a.withIndex()) {
                if (x is IrFunctionExpression) {
                    if (f.isInline && !f.parameters[i].isNoinline) {
                        val others = a.filter { it !== x }
                        x.function.parameters.forEach { hold(it.symbol, others) }
                        x.function.body?.acceptVoid(this)
                    } else if (f.runsNow(i)) x.function.body?.acceptVoid(this)
                } else {
                    x?.acceptVoid(this)
                    if (f.isInline && !f.parameters[i].isNoinline || f.runsNow(i)) called(x)
                }
            }
            // Which one runs depends on the object. Everybody overrides `toString`, so that and
            // the like do not count.
            val receiver = f.dispatchReceiverParameter?.let { a[it.indexInParameters] }
            val isNew = receiver != null && isNew(receiver)
            if ((g.isApp(f) || g.isOther(f)) && expression.superQualifierSymbol == null)
                for (v in reach.versions[f].orEmpty()) if (seen.add(v to isNew)) entered(v, isNew)
            if (g.isApp(f)) {
                r.calls.add(f)
                if (p?.isPlainSetter(f) == true) sets(p, isNew)
                if (p != null && p.isStat()) {
                    read(p)
                    if (p.isDelegated) r.bad("reads the delegated ${p.name}")
                    if (f.isDefaultAccessor()) return
                }
                if (f.isDefaultAccessor()) {
                    if (p?.isVar == true) r.varies("reads the variable ${p.name}")
                    return
                }
                val b = f.body ?: return r.bad("calls ${f.name}")
                if (f.isSuspend || f.parameters.any { it.name.asString() == "\$composer" })
                    return r.bad("calls ${f.name}")
                for ((i, q) in f.parameters.withIndex()) {
                    val x = a.getOrNull(i)
                    if (x == null) g.defaultOf(f, i)?.acceptVoid(this)
                    else hold(q.symbol, listOf(x))
                }
                val state = f.parameters.map { listOf(it.symbol in shared, it.symbol in foreign) }
                if (seen.add(Triple(f, state, starting.toSet()))) b.acceptVoid(this)
                return
            }
            if (g.isOther(f)) return other(f, a)
            val n = f.kotlinFqName.asString()
            if (n == "kotlin.Any.equals" || n.startsWith("kotlin.internal.ir.")) return
            // a fixed value of the library, or a copy of a plain data object
            if (p != null && !p.isVar && p.modality == Modality.FINAL && f.isDefaultAccessor())
                return
            // Kotlin libraries for the JVM do not say whether a getter has code
            if (
                p != null &&
                    !p.isVar &&
                    f.parent is IrPackageFragment &&
                    impureCalls.none { n.startsWith(it) } &&
                    !n.startsWith("platform.")
            )
                return
            if (f.name.asString() == "copy" && f.parentClassOrNull?.isData == true) return
            // the same for as long as the app runs
            if (n == "java.lang.System.getProperty" || n == "java.lang.System.getenv") {
                val k = ((a.firstOrNull { it != null } as? IrConst)?.value as? String).orEmpty()
                if (n.endsWith("getenv") || systemProperties.any { k.startsWith(it) }) return
                return r.varies("calls $n")
            }
            if (readingCalls.any { n.startsWith(it) }) return r.varies("calls $n")
            if (!libOk(n)) return r.bad("calls $n")
            if (a.any { it != null && isShared(it) })
                r.bad("uses a value that can change in ${f.name}")
        }

        /**
         * Such as `joinToString`, which is not inline and calls its lambda at once. But `listOf`
         * takes anything, so it only keeps it.
         */
        private fun IrSimpleFunction.runsNow(i: Int) =
            parameters[i].type.isFunction() &&
                callingPackages.any { kotlinFqName.asString().startsWith(it) }

        /** A function gets the reference [x], such as `::read`, and calls it at once. */
        private fun called(x: IrExpression?) {
            when (x) {
                is IrRichFunctionReference -> x.invokeFunction.body?.acceptVoid(this)
                is IrRichPropertyReference -> x.getterFunction.body?.acceptVoid(this)
                is IrFunctionReference -> called(x.symbol.owner)
                is IrPropertyReference -> x.getter?.owner?.let(::called)
                else -> {}
            }
        }

        private fun called(f: IrFunction) {
            val code = (f as? IrSimpleFunction)?.real() ?: f
            if (g.isApp(code) && seen.add(code)) entered(code)
        }

        /** Can other code reach and change this object? */
        private fun isShared(e: IrExpression): Boolean =
            !fixed(e.type, 0) &&
                when (e) {
                    is IrGetValue -> e.symbol in shared
                    is IrTypeOperatorCall -> isShared(e.argument)
                    is IrGetObjectValue -> g.isApp(e.symbol.owner)
                    is IrGetField -> true
                    is IrCall -> {
                        val f = e.symbol.owner.real()
                        val p = f.correspondingPropertySymbol?.owner
                        if (p != null && g.isApp(f))
                            p.isStat() ||
                                e.arguments.any { it != null && isShared(it) } ||
                                !f.isDefaultAccessor() && returnsShared(f)
                        else if (g.isApp(f) && returnsShared(f)) true
                        else
                            e.arguments.any {
                                it != null && it !is IrFunctionExpression && isShared(it)
                            }
                    }
                    is IrWhen -> e.branches.any { isShared(it.result) }
                    is IrContainerExpression ->
                        (e.statements.lastOrNull() as? IrExpression)?.let { isShared(it) } == true
                    else -> false
                }

        /** Types whose values never change. */
        private fun fixed(t: IrType, d: Int): Boolean {
            if (kindOf(t.makeNotNull()) != 0 || t.isFunction() || t.isSuspendFunction()) return true
            val c = t.classOrNull?.owner ?: return false
            val n = c.kotlinFqName.asString()
            if (
                c.isValue ||
                    c.kind == ClassKind.ENUM_CLASS ||
                    c.kind == ClassKind.ENUM_ENTRY ||
                    n in fixedTypes
            )
                return true
            if (n.startsWith("androidx.compose.") && !n.startsWith("androidx.compose.runtime."))
                return true
            if (!g.isApp(c)) return n.startsWith("java.time.") || n.startsWith("kotlinx.datetime.")
            return d < 4 &&
                c.modality == Modality.FINAL &&
                c.kind == ClassKind.CLASS &&
                c.declarations.none {
                    it is IrProperty &&
                        (it.isVar ||
                            it.isDelegated ||
                            it.backingField?.let { f -> !fixed(f.type, d + 1) } == true)
                }
        }
    }

    private val fixedTypes =
        setOf(
            "kotlin.String",
            "kotlin.Unit",
            "kotlin.Any",
            "kotlin.Nothing",
            "kotlin.collections.List",
            "kotlin.collections.Set",
            "kotlin.collections.Map",
            "kotlin.Pair",
            "kotlin.Triple",
            "kotlin.ranges.IntRange",
            "kotlin.ranges.LongRange",
            "kotlin.ranges.CharRange",
            "kotlin.text.Regex",
            "kotlin.UInt",
            "kotlin.ULong",
            "kotlin.UByte",
            "kotlin.UShort",
        )
    private val impureObjects =
        listOf(
            "kotlin.random",
            "kotlin.time.Clock",
            "kotlin.time.TimeSource",
            "kotlinx.datetime.Clock",
            "kotlin.system",
        )

    private fun libOk(n: String): Boolean =
        impureCalls.none { n.startsWith(it) } && libraryPackages.any { n.startsWith(it) }

    /** System properties that nobody changes while the app runs. */
    private val systemProperties = listOf("os.", "java.", "user.", "file.", "line.")

    /** Their functions call a lambda at once, also those that are not inline. Sequences wait. */
    private val callingPackages = listOf("kotlin.collections.", "kotlin.text.")

    /** Other results at other times, but calling them changes nothing the app can see. */
    private val readingCalls =
        listOf(
            "kotlin.random.Random.Default.",
            "kotlin.time.Clock.",
            "kotlin.time.TimeSource.",
            "kotlin.uuid.Uuid.Companion.random",
            "java.lang.System.currentTimeMillis",
            "java.lang.System.nanoTime",
            "java.util.UUID.randomUUID",
            "java.util.Calendar.getInstance",
        )
    private val impureCalls =
        listOf(
            "kotlin.random",
            "kotlin.io.print",
            "kotlin.io.read",
            "kotlin.system",
            "kotlin.time.Clock",
            "kotlin.time.TimeSource",
            "kotlin.time.measure",
            "kotlin.concurrent",
            "java.util.Random",
            "java.util.Date",
            "java.util.UUID",
            "java.util.Timer",
            "java.util.Calendar",
            "kotlin.uuid",
            "androidx.compose.runtime.snapshots.Snapshot.",
        )
    private val libraryPackages =
        listOf(
            "kotlin.",
            "androidx.compose.",
            "java.util.",
            "java.lang.StringBuilder",
            "java.lang.Object",
            "java.time.Duration",
            "kotlinx.coroutines.flow.MutableStateFlow",
            "kotlinx.coroutines.flow.MutableSharedFlow",
            "kotlinx.coroutines.flow.asStateFlow",
            "kotlinx.coroutines.flow.asSharedFlow",
            "kotlinx.coroutines.channels.Channel",
            "kotlinx.coroutines.sync.",
            "kotlinx.serialization.",
            "androidx.navigation3.runtime.",
            "platform.UIKit.UIColor",
        )

    /**
     * One initializer of a file or object, in source order. A `const val` is left out, it has no
     * order.
     *
     * @param isFixed whether it only sets a value like `12`. Nothing but code that uses the
     *   property can tell when that happens.
     */
    class Ent(
        val name: String,
        val decl: IrDeclaration,
        val prop: IrProperty?,
        val eff: Eff,
        val isFixed: Boolean = false,
    ) {
        val tag
            get() =
                if (isFixed) "=" else if (eff.acts) "!" else if (eff.impure != null) "?" else "~"
    }

    private val reach = Reach(g)

    /** Whether the init block [start] may read or write [p]. */
    fun uses(start: IrAnonymousInitializer, p: IrProperty) = p in reach.of(start)

    /** Whether [e] may read or write [p] while it runs. */
    private fun uses(e: Ent, p: IrProperty?) =
        p != null && (p in e.eff.reads || e.eff.acts && p in reach.of(e.decl))

    /** Whether the order of the two makes a difference. */
    private fun depend(a: Ent, b: Ent) =
        when {
            a.isFixed -> !b.isFixed && uses(b, a.prop)
            b.isFixed -> uses(a, b.prop)
            else ->
                a.eff.impure != null ||
                    b.eff.impure != null ||
                    a.prop in b.eff.reads ||
                    b.prop in a.eff.reads
        }

    fun seq(ds: List<IrDeclaration>): List<Ent> = ds.mapNotNull { d ->
        when (d) {
            is IrProperty ->
                d.backingField?.let { f ->
                    f.initializer
                        ?.expression
                        ?.takeIf { !d.isConst }
                        ?.let { Ent(Keys.fld(f), d, d, effect(it), it is IrConst) }
                }
            is IrAnonymousInitializer -> Ent("{}", d, null, Eff().also { it.bad("init block") })
            else -> null
        }
    }

    fun line(s: List<Ent>) = s.joinToString(";") { it.tag + it.name }

    /**
     * Differences between the initializers of the installed app and the new source that "evaluate
     * the new value when it is first read" does not reproduce.
     */
    fun initDiff(
        old: List<String>,
        now: List<Ent>,
        late: (Ent) -> Boolean,
    ): List<Pair<IrDeclaration?, String>> {
        val r = ArrayList<Pair<IrDeclaration?, String>>()
        val on = old.map { it.drop(1) }
        val names = now.map { it.name }
        if (on.count { it == "{}" } != names.count { it == "{}" })
            r.add(now.lastOrNull { it.name == "{}" }?.decl to "an init block was added or removed")
        for (e in now) if (e.name != "{}" && (e.name !in on || late(e)) && e.eff.impure != null)
            r.add(
                e.decl to
                    "${e.prop?.name} is new, and its start value depends on when it is computed (${e.eff.impure})"
            )
        // The update computes it before anybody asks for it, so it must not matter to those who run
        // earlier in the new version.
        for ((i, e) in now.withIndex()) if (e.name != "{}" && (e.name !in on || late(e)))
            now.take(i)
                .firstOrNull { uses(it, e.prop) }
                ?.let {
                    r.add(
                        e.decl to
                            "${e.prop?.name} has a new start value, and ${it.prop?.name ?: "an init block"} uses it before that"
                    )
                }
        val computed = now.filter { !it.isFixed }.mapTo(HashSet()) { it.name }
        for (o in old) if (o[0] == '!' && o.drop(1) != "{}" && o.drop(1) !in computed)
            r.add(
                null to
                    "${o.substringAfterLast('/').substringAfterLast('.')} was removed, but computing it had an effect"
            )
        val both = now.filter { it.name in on }
        val pos = HashMap<Ent, Int>()
        var bl = 0
        val blocks = on.indices.filter { on[it] == "{}" }
        for (e in both) pos[e] =
            if (e.name == "{}") blocks.getOrElse(bl++) { Int.MAX_VALUE } else on.indexOf(e.name)
        for (i in both.indices) for (j in i + 1 until both.size) {
            val a = both[i]
            val b = both[j]
            if (pos[a]!! > pos[b]!! && depend(a, b)) {
                r.add(
                    b.decl to
                        "the order of ${b.prop?.name ?: "an init block"} and ${a.prop?.name ?: "an init block"} changed"
                )
                return r
            }
        }
        return r
    }
}
