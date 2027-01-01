@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.patch

import at.quickme.overdub.compiler.codegen.Callee
import at.quickme.overdub.compiler.codegen.GCls
import at.quickme.overdub.compiler.codegen.GFn
import at.quickme.overdub.compiler.codegen.GStatic
import at.quickme.overdub.compiler.codegen.Gen
import at.quickme.overdub.compiler.codegen.Keys
import at.quickme.overdub.compiler.codegen.Unsupported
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
import org.jetbrains.kotlin.ir.expressions.impl.IrConstImpl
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
        val places = StringBuilder()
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

                // The dump only has the name, which stays when two parameters change places.
                override fun visitValueAccess(expression: IrValueAccessExpression) {
                    val p = expression.symbol.owner
                    if (p is IrValueParameter) places.append(p.indexInParameters).append(' ')
                    super.visitValueAccess(expression)
                }

                override fun visitFunctionAccess(expression: IrFunctionAccessExpression) {
                    val f = expression.symbol.owner.let { (it as? IrSimpleFunction)?.real() ?: it }
                    if (f.kotlinFqName.asString() in noiseCalls) {
                        expression.acceptVoid(
                            object : IrVisitorVoid() {
                                override fun visitElement(element: IrElement) {
                                    element.acceptChildrenVoid(this)
                                }

                                override fun visitConst(expression: IrConst) {
                                    if (expression.value is String) noise.add(expression.render())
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
                        constKey(f).let { if (it != "") ref.add(Keys.fn(f) + it) }
                        (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner?.let { p ->
                            if (g.isOutOfReach(p)) ref.add("new " + Keys.prop(p))
                        }
                        if (f.isInline && f.body != null && seen.add(f)) more.add(f.body!!)
                    }
                    home(f)
                    if (g.isOther(f)) ref.addAll(ofOther(f))
                    for (i in f.parameters.indices) if (expression.arguments.getOrNull(i) == null) {
                        // an override takes the value from above it, also from another module
                        val owner = g.defaultOwner(f, i) ?: continue
                        if (g.isOther(owner)) ref.add(defaultOfOther(owner, i))
                        else if (g.isApp(f))
                            g.defaultOf(owner, i)?.let { if (seen.add(it)) more.add(it) }
                    }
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
                .filterNot { l -> keyMeta.matches(l) || noise.any { l.endsWith(it) } }
                .joinToString("\n")
        )
        sb.append(ref).append(places)
        for (m in more) sb.append(text(m, seen))
        return sb.toString()
    }

    /** What the native code of a call of [f] contains of its module or relies on. */
    private fun ofOther(f: IrFunction): List<String> = buildList {
        f.parentClassOrNull?.let { add(Keys.cls(it)) }
        val known = g.others.find(f)
        if (known == null) add(g.others.around(f))
        else {
            if (known.sig != "") add(Keys.fn(f) + known.sig)
            if (f.isInline) add("inline " + Keys.fn(f) + known.content)
        }
    }

    /** Compose writes the place in the file next to every composable lambda. */
    private val keyMeta =
        Regex(" *FunctionKeyMeta\\(key = -?\\d+, startOffset = -?\\d+, endOffset = -?\\d+\\)")

    private fun defaultOfOther(f: IrFunction, i: Int) =
        "default ${Keys.fn(f)}#$i " + (g.others.default(f, i)?.content ?: g.others.around(f))

    private val noiseCalls =
        listOf("sourceInformation", "sourceInformationMarkerStart", "traceEventStart").mapTo(
            HashSet()
        ) {
            "androidx.compose.runtime.$it"
        }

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

        /** A library gets a function and may call it at once, which can read more than [reads]. */
        var gives = false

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
        forOthers(parameters) {
            run(e)
            // Whoever leaves it out does not see what it does.
            if (e is IrExpression) callAll(listOf(e))
        }

    /** The same for the first use of an `object`. */
    internal fun effectOfObject(c: IrClass): OtherEffect = forOthers(emptyList()) { objectInit(c) }

    private fun forOthers(shared: List<IrValueParameter>, run: E.() -> Unit): OtherEffect {
        val r = Eff()
        val e = E(r, HashSet(), shared.mapTo(HashSet<IrSymbol>()) { it.symbol }, limit = 200)
        // Whoever calls it looks at the functions that it gets.
        for (p in shared) e.functions[p.symbol] = callers
        e.run()
        return OtherEffect(
            r.impure,
            r.acts,
            r.reads.mapTo(LinkedHashSet()) { Keys.forAll(Keys.prop(it)) } + r.readsOfOthers,
        )
    }

    /** Stands for a function that the caller of all this has to look at. */
    private val callers: IrExpression = IrConstImpl.constNull(0, 0, g.builtIns.nothingNType)

    private val usedFromOutside = HashMap<IrFunction, Set<IrValueDeclaration>>()

    /** The variables that the lambda or local function [f] uses from around it. */
    private fun outside(f: IrFunction) =
        usedFromOutside.getOrPut(f) {
            val used = LinkedHashSet<IrValueDeclaration>()
            val own = HashSet<IrValueDeclaration>(f.parameters)
            f.body?.acceptVoid(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        if (element is IrValueDeclaration) own.add(element)
                        element.acceptChildrenVoid(this)
                    }

                    override fun visitValueAccess(expression: IrValueAccessExpression) {
                        used.add(expression.symbol.owner)
                        super.visitValueAccess(expression)
                    }
                }
            )
            used - own
        }

    /** After so many functions that return something, the answer is "somebody else may have it". */
    private val mostQuestions = 1_000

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

        /** Variables and parameters with an object that others have, too. */
        private val taken = HashSet<IrSymbol>()

        /** Those among [taken] that can change. A list cannot, only what is in it. */
        private val changing = HashSet<IrSymbol>()

        /** The same as [taken] if only something in the object is of others. */
        private val holding = HashSet<IrSymbol>()

        /** Properties of the objects made here that hold something of others. */
        private val foreign = HashSet<IrProperty>()

        /** Parameters and variables that hold a function, and where it comes from. */
        val functions = HashMap<IrSymbol, IrExpression>()

        /** The expressions that [called] looks into right now. */
        private val looking = HashSet<IrExpression>()

        /** @param isNew whether nobody else has the object of this member */
        fun entered(f: IrFunction, isNew: Boolean = false) {
            r.calls.add(f)
            if (!isNew) f.dispatchReceiverParameter?.let { shared.add(it.symbol) }
            val p = (f as? IrSimpleFunction)?.correspondingPropertySymbol?.owner
            if (p != null && p.isStat() && !p.isDelegated) read(p)
            else if (p?.isVar == true) r.varies("reads the variable ${p.name}")
            if (f is IrConstructor) ctor(f.parentAsClass)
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
            defaults(f, arguments)
        }

        /** The values of [f] that a call leaves out. */
        private fun defaults(f: IrFunction, arguments: List<IrExpression?>) {
            for (i in f.parameters.indices) if (arguments.getOrNull(i) == null) {
                val owner = g.defaultOwner(f, i) ?: continue
                if (g.isOther(owner)) {
                    r.defaultsOfOthers.add("default:${Keys.fn(owner)}#$i")
                    other(f.name, g.others.default(owner, i))
                } else if (g.isApp(f)) g.defaultOf(owner, i)?.acceptVoid(this)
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
            super.visitVariable(declaration)
            declaration.initializer?.let { hold(declaration.symbol, listOf(it)) }
            if (!declaration.isVar) keep(declaration.symbol, declaration.initializer)
        }

        override fun visitSetValue(expression: IrSetValue) {
            super.visitSetValue(expression)
            hold(expression.symbol, listOf(expression.value))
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
            f.correspondingPropertySymbol?.owner?.let { sets(it, isNew, expression.value) }
                ?: if (!isNew) r.bad("sets ${f.name}") else Unit
            super.visitSetField(expression)
        }

        override fun visitStringConcatenation(expression: IrStringConcatenation) {
            super.visitStringConcatenation(expression)
            if (expression.arguments.any { isShared(it) }) r.varies("reads a value that can change")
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
            ctor(c)
            starting.remove(c)
        }

        private fun sets(p: IrProperty, isNew: Boolean, value: IrExpression? = null) {
            if (value != null && !isNew(value, inside = true)) foreign.add(p)
            val isOwn = if (p.isStat()) p.parent in starting else isNew
            if (!isOwn) r.bad("sets ${p.name}")
        }

        private fun hold(variable: IrSymbol, values: List<IrExpression?>) {
            for (x in values) if (x != null) {
                if (isShared(x)) shared.add(variable)
                if (!isNew(x)) {
                    taken.add(variable)
                    if (canChange(x)) changing.add(variable)
                }
                if (!isNew(x, inside = true)) holding.add(variable)
            }
        }

        private fun stateOf(p: IrValueDeclaration) =
            listOf(shared, taken, changing, holding).map { p.symbol in it }

        /** A parameter of the type `Iterable` can hold a list, which cannot change. */
        private fun canChange(x: IrExpression): Boolean =
            when {
                fixed(x.type, 0) -> false
                x is IrTypeOperatorCall -> canChange(x.argument)
                x is IrGetValue -> x.symbol in shared || x.symbol !in taken || x.symbol in changing
                else -> true
            }

        /**
         * Before the code of [f] runs: what its parameters hold.
         *
         * @param canBePart whether they can also be something in one of the values, as in
         *   `listOf(names).forEach { it.add(1) }`
         * @param values what each of them can be. Null stands for anything
         */
        private fun give(
            f: IrFunction,
            canBePart: Boolean = false,
            values: (Int) -> List<IrExpression?>?,
        ) {
            for ((i, p) in f.parameters.withIndex()) {
                val all = values(i)
                if (all != null) {
                    hold(p.symbol, all.map { it ?: g.defaultOf(f, i) })
                    if (canBePart && p.symbol in taken) changing.add(p.symbol)
                } else if (!p.type.isFixedValue())
                    for (state in listOf(taken, changing, holding)) state.add(p.symbol)
            }
        }

        /**
         * Runs [code] of [f] if it has not run like this yet: what it does depends on whose objects
         * it gets, and on the functions among its arguments. The same goes for what a lambda uses
         * from around it.
         */
        private fun once(f: IrFunction, argument: (Int) -> IrExpression?, code: () -> Unit) {
            val given = f.parameters.indices.map { functionIn(argument(it)) }
            val state = f.parameters.map(::stateOf)
            val around = HashSet<Any?>()
            for (v in outside(f)) stateAround(v, around)
            for (x in given) stateAround(x, around)
            if (!seen.add(listOf(f, state, given, around, starting.toSet(), foreign.size))) return
            // It can call itself with others.
            val before = HashMap(functions)
            for ((p, x) in f.parameters.zip(given)) {
                if (x != null) functions[p.symbol] = x else functions.remove(p.symbol)
            }
            code()
            functions.clear()
            functions.putAll(before)
        }

        /** Puts the state of [v] into [all], and of all that a function in there uses. */
        private fun stateAround(v: IrValueDeclaration, all: HashSet<Any?>) {
            val function = functions[v.symbol]
            if (all.add(listOf(v, stateOf(v), function))) stateAround(function, all)
        }

        private fun stateAround(x: IrExpression?, all: HashSet<Any?>) {
            when (x) {
                is IrFunctionExpression -> for (v in outside(x.function)) stateAround(v, all)
                is IrCallableReference<*> ->
                    for (a in x.arguments) if (a is IrGetValue) stateAround(a.symbol.owner, all)
                is IrRichCallableReference<*> ->
                    for (a in x.boundValues) if (a is IrGetValue) stateAround(a.symbol.owner, all)
                else -> {}
            }
        }

        private fun IrType.isFixedValue() = makeNotNull().let { kindOf(it) != 0 || it.isString() }

        /**
         * Whether only this start value has the object, so that nobody sees how it changes. This is
         * stricter than [isShared]: a list never changes, but what is in it can.
         *
         * @param inside whether that also goes for everything that one can get from it
         */
        private fun isNew(e: IrExpression, inside: Boolean = false): Boolean {
            if (e.type.isFixedValue()) return true
            return when (e) {
                is IrGetValue ->
                    e.symbol !in shared && e.symbol !in taken && (!inside || e.symbol !in holding)
                is IrTypeOperatorCall -> isNew(e.argument, inside)
                is IrGetObjectValue -> e.symbol.owner.let { !g.isApp(it) && !g.isOther(it) }
                is IrGetEnumValue,
                is IrGetField -> false
                is IrConstructorCall -> !inside || areNew(e)
                is IrCall -> isResultNew(e, inside)
                is IrWhen -> e.branches.all { isNew(it.result, inside) }
                is IrTry -> isNew(e.tryResult, inside) && e.catches.all { isNew(it.result, inside) }
                is IrVararg -> !inside || e.values().all { isNew(it, inside = true) }
                is IrContainerExpression ->
                    (e.statements.lastOrNull() as? IrExpression)?.let { isNew(it, inside) } != false
                is IrConst,
                is IrStringConcatenation,
                is IrFunctionExpression,
                is IrCallableReference<*>,
                is IrRichCallableReference<*>,
                is IrClassReference,
                is IrThrow,
                is IrReturn,
                is IrBreakContinue -> true
                else -> false
            }
        }

        private fun IrVararg.values() = elements.mapNotNull {
            it as? IrExpression ?: (it as? IrSpreadElement)?.expression
        }

        /** Whether nobody else has the arguments of [e], also those that it leaves out. */
        private fun areNew(e: IrFunctionAccessExpression): Boolean {
            val f = e.symbol.owner
            return f.parameters.indices.all { i ->
                (e.arguments.getOrNull(i) ?: g.defaultOf(f, i))?.let { isNew(it, inside = true) } !=
                    false
            }
        }

        private fun isResultNew(e: IrCall, inside: Boolean): Boolean {
            val f = e.symbol.owner.real()
            val p = f.correspondingPropertySymbol?.owner
            return when {
                // it does not say what its functions return
                g.isOther(f) -> false
                e.arguments.firstOrNull()?.type?.isFunctionTypeOrSubtype() == true &&
                    f.name.asString() == "invoke" -> false
                p != null && (p.isStat() || p in foreign) -> false
                // It goes through what others have, but it is an object of its own.
                !inside && !g.isApp(f) && f.name.asString() in iterators -> true
                g.isApp(f) && !f.isDefaultAccessor() -> !returns(f) { !isNew(it, inside) }
                else ->
                    e.arguments.all {
                        val function =
                            when (it) {
                                is IrFunctionExpression -> it.function
                                is IrRichFunctionReference -> it.invokeFunction
                                is IrFunctionReference -> it.symbol.owner
                                else -> null
                            }
                        if (function != null) !returns(function) { x -> !isNew(x, inside) }
                        else it == null || isNew(it, inside = true)
                    }
            }
        }

        /** The functions whose results are looked at right now, and how many there were. */
        private val asked = HashSet<IrFunction>()
        private var questions = 0

        /** Whether [f] may return such a value. */
        private fun returns(f: IrFunction, isWanted: (IrExpression) -> Boolean): Boolean {
            val body = f.body ?: return true
            if (++questions > mostQuestions) return true
            // it calls itself: the other results decide
            if (!asked.add(f)) return false
            var found = body is IrExpressionBody && isWanted(body.expression)
            body.acceptVoid(
                object : IrVisitorVoid() {
                    override fun visitElement(element: IrElement) {
                        if (!found) element.acceptChildrenVoid(this)
                    }

                    override fun visitReturn(expression: IrReturn) {
                        if (expression.returnTargetSymbol == f.symbol && isWanted(expression.value))
                            found = true
                        super.visitReturn(expression)
                    }
                }
            )
            asked.remove(f)
            return found
        }

        private fun read(p: IrProperty) {
            r.reads.add(p)
            if (p.isVar) r.varies("reads the variable ${p.name}")
        }

        fun IrProperty.isStat() =
            g.isApp(this) && (parent is IrFile || (parent as? IrClass)?.kind == ClassKind.OBJECT)

        private fun ctor(c: IrClass) {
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
                give(k) { listOf(e.arguments[it]) }
                defaults(k, e.arguments)
                once(k, { e.arguments[it] ?: g.defaultOf(k, it) }) {
                    for (d in c.declarations) if (d is IrProperty) {
                        val start = d.backingField?.initializer?.expression ?: continue
                        if (!isNew(start, inside = true)) foreign.add(d)
                    }
                    // the class above it starts first
                    k.body?.acceptVoid(this)
                    ctor(c)
                }
            } else if (g.isOther(k)) {
                other(k, e.arguments)
                callAll(e.arguments)
            } else if (!c.isData && !libOk(c.kotlinFqName.asString()))
                r.bad("creates ${c.kotlinFqName}")
            // `IntArray(9) { size }`
            else if (
                c.kotlinFqName.asString().let { it.startsWith("kotlin.") && it.endsWith("Array") }
            )
                callAll(e.arguments)
            else if (e.arguments.any { it.isFunction() } && !waits(c.kotlinFqName.asString()))
                r.gives = true
        }

        /** Somebody calls the functions among [a], with values that nobody knows. */
        fun callAll(a: List<IrExpression?>) {
            for (x in a) if (x?.type?.isFunctionTypeOrSubtype() == true) called(x) { null }
        }

        /** Also `Comparator { a, b -> … }`. */
        private fun IrExpression?.isFunction() =
            this != null &&
                (type.isFunctionTypeOrSubtype() ||
                    type.isSuspendFunction() ||
                    this is IrTypeOperatorCall && operator == IrTypeOperator.SAM_CONVERSION)

        override fun visitCall(expression: IrCall) {
            if (r.acts) return
            val f = expression.symbol.owner.real()
            val p = f.correspondingPropertySymbol?.owner
            val a = expression.arguments
            for ((i, x) in a.withIndex()) {
                if (x !is IrFunctionExpression) x?.acceptVoid(this)
                val runs = f.isInline && !f.parameters[i].isNoinline || f.runsNow(i)
                // A function of this module calls it in its own code.
                if (g.isOther(f)) {
                    if (x?.type?.isFunctionTypeOrSubtype() == true) called(x) { null }
                } else if (g.isApp(f)) {
                    // the code of the function says what it does with it
                } else if (runs) called(x, canBePart = true) { a.filter { it !== x } }
                else if (x.isFunction() && !f.onlyKeeps(i) && !waits(f.kotlinFqName.asString()))
                    r.gives = true
            }
            if (
                f.name.asString() == "invoke" &&
                    a.firstOrNull()?.type?.isFunctionTypeOrSubtype() == true
            )
                return called(a[0]) { listOfNotNull(a.getOrNull(it + 1)) }
            // Which one runs depends on the object. Everybody overrides `toString`, so that and
            // the like do not count.
            val receiver = f.dispatchReceiverParameter?.let { a[it.indexInParameters] }
            val isNew = receiver != null && isNew(receiver)
            if ((g.isApp(f) || g.isOther(f)) && expression.superQualifierSymbol == null)
                for (v in reach.versions[f].orEmpty()) {
                    give(v) { listOf(a.getOrNull(it)) }
                    once(v, a::getOrNull) { entered(v, isNew) }
                }
            if (g.isApp(f)) {
                r.calls.add(f)
                if (p?.isPlainSetter(f) == true) sets(p, isNew, a.lastOrNull())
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
                defaults(f, a)
                give(f) { listOf(a.getOrNull(it)) }
                once(f, { a.getOrNull(it) ?: g.defaultOf(f, it) }) { b.acceptVoid(this) }
                return
            }
            if (g.isOther(f)) other(f, a) else library(f) { listOf(a.getOrNull(it)) }
        }

        /** @param values what each argument can be, see [give] */
        private fun library(f: IrSimpleFunction, values: (Int) -> List<IrExpression?>?) {
            val p = f.correspondingPropertySymbol?.owner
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
                val name = f.parameters.indices.firstNotNullOfOrNull { values(it)?.singleOrNull() }
                val k = ((name as? IrConst)?.value as? String).orEmpty()
                if (n.endsWith("getenv") || systemProperties.any { k.startsWith(it) }) return
                return r.varies("calls $n")
            }
            if (readingCalls.any { n.startsWith(it) }) return r.varies("calls $n")
            if (!libOk(n)) return r.bad("calls $n")
            gets(f, values)
        }

        /** Whether the library [f] can see or change something of others in its arguments. */
        private fun gets(f: IrSimpleFunction, values: (Int) -> List<IrExpression?>?) {
            for (i in f.parameters.indices) {
                val all = values(i)
                val canChange =
                    if (all == null) !fixed(f.parameters[i].type, 0)
                    else all.any { it != null && isShared(it) }
                if (canChange && !f.onlyKeeps(i))
                    return r.bad("uses a value that can change in ${f.name}")
                // `list.add(box)`
                if (all == null || all.any { it != null && !isNew(it, inside = true) })
                    values(0)?.forEach { to ->
                        if (to is IrGetValue) holding.add(to.symbol)
                        // `group.items.add(box)`
                        (to as? IrCall)?.symbol?.owner?.real()?.correspondingPropertySymbol?.let {
                            if (g.isApp(it.owner)) foreign.add(it.owner)
                        }
                    }
            }
        }

        /**
         * Whether the library knows nothing about the parameter [i], as in `a to b` and
         * `listOf(a)`. It can only pass it on.
         */
        private fun IrFunction.onlyKeeps(i: Int): Boolean {
            val p = parameters[i]
            if (p.kind == IrParameterKind.DispatchReceiver) return false
            // it reads all of the object
            if (kotlinFqName.asString().startsWith("kotlinx.serialization.")) return false
            return (p.varargElementType ?: p.type).isAnything()
        }

        private fun IrType.isAnything(): Boolean =
            (classifierOrNull?.owner as? IrTypeParameter)?.superTypes?.all {
                it.isNullableAny() || it.isAny() || it.isAnything()
            } == true

        /**
         * Such as `joinToString`, which is not inline and calls its lambda at once. But `listOf`
         * takes anything, so it only keeps it.
         */
        private fun IrSimpleFunction.runsNow(i: Int) =
            parameters[i].type.isFunction() &&
                callingPackages.any { kotlinFqName.asString().startsWith(it) }

        /**
         * Somebody calls the function [x], such as `::read` or `{ count }`.
         *
         * @param values what each argument can be, see [give]
         */
        private fun called(
            x: IrExpression?,
            canBePart: Boolean = false,
            values: (Int) -> List<IrExpression?>?,
        ) {
            when (x) {
                null -> {}
                is IrFunctionExpression -> code(x.function, canBePart, values)
                is IrRichFunctionReference ->
                    code(x.invokeFunction, canBePart, after(x.boundValues, values))
                is IrRichPropertyReference ->
                    code(x.getterFunction, canBePart, after(x.boundValues, values))
                is IrFunctionReference -> referred(x, x.symbol.owner, canBePart, values)
                is IrPropertyReference ->
                    x.getter?.owner?.let { referred(x, it, canBePart, values) }
                // none at all, or [callers]
                is IrConst -> {}
                is IrGetValue if x.symbol in functions ->
                    lookInto(x) { called(functions[x.symbol], canBePart, values) }
                is IrTypeOperatorCall if x.argument.type.isFunctionTypeOrSubtype() ->
                    lookInto(x) { called(x.argument, canBePart, values) }
                is IrWhen ->
                    lookInto(x) { x.branches.forEach { called(it.result, canBePart, values) } }
                // `names::add` as a function that returns nothing
                is IrContainerExpression ->
                    lookInto(x) {
                        called(x.statements.lastOrNull() as? IrExpression, canBePart, values)
                    }
                is IrCall if x.keptFunction() != null ->
                    lookInto(x) { called(x.keptFunction(), canBePart, values) }
                else ->
                    if (x.type.isFunctionTypeOrSubtype())
                        r.bad("calls a function that is kept somewhere")
            }
        }

        /** A recursive function can get itself back: `more(n - 1, then ?: {})`. */
        private fun lookInto(x: IrExpression, look: () -> Unit) {
            if (!looking.add(x)) return
            look()
            looking.remove(x)
        }

        /** What is in `val format = { … }` of a file or an object. */
        private fun IrCall.keptFunction(): IrExpression? {
            val f = symbol.owner.real()
            val p = f.correspondingPropertySymbol?.owner ?: return null
            return if (p.isStat() && !p.isVar && !p.isDelegated && f.isDefaultAccessor())
                p.backingField?.initializer?.expression
            else null
        }

        private fun after(
            bound: List<IrExpression>,
            values: (Int) -> List<IrExpression?>?,
        ): (Int) -> List<IrExpression?>? = {
            if (it < bound.size) listOf(bound[it]) else values(it - bound.size)
        }

        private fun code(
            f: IrFunction,
            canBePart: Boolean,
            values: (Int) -> List<IrExpression?>?,
        ) {
            give(f, canBePart, values)
            once(f, { values(it)?.singleOrNull() }) { f.body?.acceptVoid(this) }
        }

        /** Those that [x] does not hold itself come from the caller, in this order. */
        private fun referred(
            x: IrMemberAccessExpression<*>,
            f: IrFunction,
            canBePart: Boolean,
            values: (Int) -> List<IrExpression?>?,
        ) {
            val code = (f as? IrSimpleFunction)?.real() ?: f
            val open = code.parameters.indices.filter { x.arguments.getOrNull(it) == null }
            val all = { i: Int ->
                x.arguments.getOrNull(i)?.let(::listOf) ?: values(open.indexOf(i))
            }
            if (g.isOther(code)) {
                other(code, code.parameters.indices.map { all(it)?.singleOrNull() })
                return callAll(code.parameters.indices.flatMap { all(it).orEmpty() })
            }
            if (!g.isApp(code)) {
                if (code is IrSimpleFunction) return library(code, all)
                val c = code.parentAsClass
                if (!c.isData && !libOk(c.kotlinFqName.asString()))
                    r.bad("creates ${c.kotlinFqName}")
                return
            }
            give(code, canBePart, all)
            val receiver = code.dispatchReceiverParameter?.symbol
            val isNew = receiver != null && receiver !in taken && receiver !in shared
            once(code, { all(it)?.singleOrNull() }) { entered(code, isNew) }
        }

        private fun keep(symbol: IrSymbol, function: IrExpression?) {
            functionIn(function)?.let { functions[symbol] = it }
        }

        /** Where a function comes from. A parameter can hold another one each time. */
        private fun functionIn(x: IrExpression?): IrExpression? {
            var f = x ?: return null
            while (f is IrTypeOperatorCall) f = f.argument
            // null counts as a function that does nothing
            if (!f.type.isFunctionTypeOrSubtype())
                return (f as? IrConst)?.takeIf { it.value == null }
            return if (f is IrGetValue) functions[f.symbol] else f
        }

        /** Can other code reach and change this object? */
        private fun isShared(e: IrExpression): Boolean =
            !fixed(e.type, 0) &&
                when (e) {
                    is IrGetValue -> e.symbol in shared || e.symbol in changing
                    is IrTypeOperatorCall -> isShared(e.argument)
                    is IrGetObjectValue -> g.isApp(e.symbol.owner)
                    is IrGetField -> true
                    is IrCall -> {
                        val f = e.symbol.owner.real()
                        val p = f.correspondingPropertySymbol?.owner
                        if (g.isOther(f)) true
                        else if (p != null && g.isApp(f))
                            p.isStat() ||
                                p in foreign ||
                                e.arguments.any { it != null && isShared(it) } ||
                                !f.isDefaultAccessor() && returns(f) { isShared(it) }
                        else if (g.isApp(f) && returns(f) { isShared(it) }) true
                        // `boxes.first()` is a box that others have, too
                        else
                            !g.isApp(f) && f.returnType.isAnything() && !isNew(e) ||
                                e.arguments.any {
                                    it != null && it !is IrFunctionExpression && isShared(it)
                                }
                    }
                    is IrVararg -> e.values().any(::isShared)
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
            if (!g.isApp(c)) return fixedPackages.any(n::startsWith)
            val isKnown =
                when (c.modality) {
                    Modality.FINAL -> c.kind == ClassKind.CLASS || c.kind == ClassKind.OBJECT
                    Modality.SEALED -> c.sealedSubclasses.all { fixed(it.owner.defaultType, d + 1) }
                    else -> false
                }
            return d < 4 &&
                isKnown &&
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
            "kotlin.collections.Map.Entry",
            "kotlin.collections.IndexedValue",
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
    private val fixedPackages =
        listOf("java.time.", "kotlinx.datetime.", "org.jetbrains.compose.resources.")
    private val iterators = setOf("iterator", "listIterator")

    /** These keep a function for later. */
    private val waiting =
        setOf(
            "kotlin.lazy",
            "kotlin.sequences.generateSequence",
            "kotlin.sequences.sequence",
            "kotlinx.coroutines.flow.flow",
        )

    /** These functions of Compose call theirs at once. The others keep it, such as `clickable`. */
    private val callingInCompose =
        setOf(
            "androidx.compose.animation.core.keyframes",
            "androidx.compose.animation.core.keyframesWithSpline",
            "androidx.compose.foundation.gestures.DraggableAnchors",
            "androidx.compose.material.DraggableAnchors",
            "androidx.compose.material3.DraggableAnchors",
            "androidx.compose.runtime.snapshots.SnapshotStateList",
        )

    private fun waits(n: String) =
        n in waiting ||
            // `lambda == null`
            n.startsWith("kotlin.internal.ir.") ||
            n.startsWith("androidx.compose.") && n !in callingInCompose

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
        p != null && (p in e.eff.reads || (e.eff.acts || e.eff.gives) && p in reach.of(e.decl))

    /** The one of [changed] that a library may have read for the start value of [p]. */
    fun mayRead(p: IrProperty, e: Eff, changed: Set<IrProperty>): IrProperty? =
        if (!e.gives) null else reach.of(p).firstOrNull { it in changed }

    /** Whether the order of the two makes a difference. */
    private fun depend(a: Ent, b: Ent) =
        when {
            a.isFixed -> !b.isFixed && uses(b, a.prop)
            b.isFixed -> uses(a, b.prop)
            else ->
                a.eff.impure != null || b.eff.impure != null || uses(a, b.prop) || uses(b, a.prop)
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
