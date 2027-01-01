@file:OptIn(org.jetbrains.kotlin.ir.symbols.UnsafeDuringIrConstructionAPI::class)

package at.quickme.overdub.compiler.codegen

import at.quickme.overdub.compiler.Annotations
import at.quickme.overdub.compiler.host.AbsentLibraries
import at.quickme.overdub.compiler.objectMessage
import at.quickme.overdub.compiler.parts.Others
import at.quickme.overdub.compiler.parts.TypeTokens
import at.quickme.overdub.compiler.parts.Version
import at.quickme.overdub.compiler.parts.superNames
import at.quickme.overdub.op.Op
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.ir.*
import org.jetbrains.kotlin.ir.declarations.*
import org.jetbrains.kotlin.ir.expressions.*
import org.jetbrains.kotlin.ir.symbols.*
import org.jetbrains.kotlin.ir.types.*
import org.jetbrains.kotlin.ir.util.*
import org.jetbrains.kotlin.ir.visitors.*

class Label {
    var pos = -1
    val uses = ArrayList<Int>()
}

class Loc(val reg: Int, val k: Int, val ref: Boolean)

/** A lambda of the caller that may suspend, see [Gen.suspending]. */
class SuspArg(val reg: Int)

class LamArg(
    val e: IrFunctionExpression,
    val vars: Map<Any, Any>,
    val tsub: Map<IrTypeParameterSymbol, IrType>,
    /** The file that the lambda is in, see [FnGen.source]. */
    val source: IrFileEntry?,
)

class Target(val dst: Int, val k: Int, val label: Label, val depth: Int, val isFn: Boolean)

class LoopT(val brk: Label, val cont: Label, val depth: Int)

/** Where a return or a jump out of an interpreted lambda continues in the function around it. */
class NT(val id: Int, val label: Label, val dst: Int, val k: Int, val depth: Int)

class TryCtx(val finally: (() -> Unit)?) {
    val segs = ArrayList<IntArray>()
    val fsegs = ArrayList<IntArray>()
    var open = -1
    var fopen = -1
    var wantOpen = false
}

/** Shared state of one compilation. */
class Gen
internal constructor(
    val jvm: Boolean,
    val appModule: IrModuleFragment,
    val interp: Set<IrClass>,
    val newProps: Set<IrProperty>,
    val templates: Map<String, IrSimpleFunction>,
    val rt: (String) -> IrSimpleFunction,
    val builtIns: IrBuiltIns,
    internal val others: Others,
    val clr: Boolean = false,
) {
    val natives = LinkedHashMap<String, Native>()
    val an = Analysis(this)
    val rootsForDefaults = LinkedHashSet<IrFunction>()
    private val later = ArrayDeque<IrFunction>()
    val appFns = LinkedHashMap<IrFunction, GFn>()
    val classes = LinkedHashMap<Any, GCls>()
    val statics = LinkedHashMap<Any, GStatic>()
    private val queue = ArrayDeque<() -> Unit>()
    private val refFns = LinkedHashMap<String, GFn>()

    init {
        Keys.isInterp = ::isInterp
    }

    /**
     * Translates as much of [c] as possible. This looks for what an update could need one day; a
     * class that really is in an update reports its problems when it is linked.
     */
    fun translate(c: IrClass) {
        fun attempt(step: () -> Unit) =
            try {
                step()
                true
            } catch (_: Unsupported) {
                false
            } catch (_: RuntimeException) {
                false // code of the compiler that does not know our kind of classes
            }
        attempt {
            cls(c, emptyMap())
            if (c.kind == ClassKind.OBJECT && isInterp(c)) objStatic(c)
            for (k in c.constructors) ctorFn(k, emptyMap(), Unit)
        }
        attempt { drain() }
    }

    fun isApp(f: IrDeclaration): Boolean {
        var p: IrDeclarationParent? = f.parent
        while (p != null && p !is IrPackageFragment) p = (p as? IrDeclaration)?.parent
        return p is IrFile && p.module === appModule
    }

    /** Whether [f] belongs to another module of the app that updates can change. */
    fun isOther(f: IrDeclaration): Boolean = others.has(f)

    fun isInterp(c: IrClass): Boolean =
        c in interp || (isApp(c) && c.isInsideCode()) || others.replaced(c)

    val ownEnums by lazy { interp.filter { it.kind == ClassKind.ENUM_CLASS } }

    /** The enums in the update, each with the names of all above it. */
    val enums: List<Set<String>> by lazy {
        ownEnums.map(::superNames) +
            others.parts.flatMap { p -> p.classes.values.filter { "kotlin.Enum" in it } }
    }

    /** The arrays that the code of this module has anywhere. */
    internal val arraysInCode by lazy { ArraysInCode(appModule).find() }
    internal val arrayElements = HashMap<IrClass, List<IrClass>>()

    /** Whether there is code to call, also if only another module has it. */
    fun hasBody(f: IrSimpleFunction): Boolean =
        if (isOther(f)) f.modality != Modality.ABSTRACT
        else f.body != null && f.body !is IrSyntheticBody

    private val foreign = HashMap<String, GFn>()

    /** Stands for a function that another module contributes to the update. */
    private fun other(
        name: String,
        pk: List<Int>,
        ret: Int,
        suspend: Boolean,
        member: String = "",
    ) =
        foreign.getOrPut(name) {
            GFn(name.substringAfter(':'), pk, ret, suspend).also { it.ext = Ext(name, member) }
        }

    /** The code of a function of another module, for calls that cannot go through the app. */
    fun otherFn(f: IrFunction): GFn =
        other(
            "fn:" + Keys.fn(f),
            f.parameters.map { kindOf(it.type) },
            if (f.isSusp || f is IrConstructor) 0 else kindOf(f.returnType),
            f.isSusp,
        )

    /** What a class of another module does with a new object that already exists. */
    fun otherCtor(c: IrConstructor): GFn =
        other(
            "ctor:" + Keys.fn(c),
            listOf(0) + c.parameters.map { kindOf(it.type) },
            0,
            false,
        )

    /** A call of a function of another module by its name. */
    fun callee(f: IrFunction): Callee {
        // stops here if that module does not know the function
        others.function(f)
        return Callee(Keys.fn(f), true, f.isInline, f.isOverridable())
    }

    /** Patch build only: classes that keep their identity although they changed. */
    var extended: Map<IrClass, Extended> = emptyMap()

    fun added(f: IrField?): Extended? =
        (f?.parent as? IrClass)?.let { extended[it] }?.takeIf { f in it.added }

    /**
     * Patch build only: those of [newProps] with a getter that native code enters. The patch
     * replaces the getter, and whoever calls it does not have to change.
     */
    var enteredProps: Set<IrProperty> = emptySet()

    /** Whether the getter in the installed app still reads the old value of [p]. */
    fun isOutOfReach(p: IrProperty): Boolean = p in newProps && p !in enteredProps

    /** Patch build only: overridable members of native classes that the installed app lacks. */
    var newMembers: Set<IrSimpleFunction> = emptySet()

    fun isNewMember(f: IrSimpleFunction) = f in newMembers || isOther(f) && others.isNewMember(f)

    /** Whether the installed app has this native function. Null for a store build. */
    var offered: ((String) -> Boolean)? = null

    /**
     * New members that a native class has through a function it inherits, or through one it had
     * before: with `abstract fun make(): Any` as `: Word`, `override fun make(): Word` stays.
     */
    var inherited: Map<IrSimpleFunction, List<Pair<IrClass, IrSimpleFunction>>> = emptyMap()

    /**
     * A call of a new member. Native code has no table for it, so the linker makes one of all
     * [versions] in the app, also those in other modules.
     */
    fun virtual(f: IrSimpleFunction): GFn =
        other(
            "virtual:" + Keys.fn(f),
            f.parameters.map { kindOf(it.type) },
            if (f.isSuspend) 0 else kindOf(f.returnType),
            f.isSuspend,
            Keys.member(f),
        )

    /** The versions of new members that the installed classes of this module have. */
    internal fun versions(): List<Version> {
        fun depth(c: IrClass): Int =
            1 + (c.superTypes.mapNotNull { it.classOrNull?.owner }.maxOfOrNull(::depth) ?: 0)
        val own =
            newMembers
                .filter { it.body != null }
                .flatMap { v ->
                    (listOf(v) + v.allOverridden().filter { !it.isFakeOverride && isNewMember(it) })
                        .map { f -> Triple(f, v.parentAsClass, v) }
                }
        val all = own + inherited.flatMap { (f, l) -> l.map { (c, v) -> Triple(f, c, v) } }
        return all.map { (f, c, v) ->
                val g = other("virtual:" + Keys.fn(f), emptyList(), 0, false)
                val pk = f.parameters.map { kindOf(it.type) }
                val ret = if (f.isSuspend) 0 else kindOf(f.returnType)
                val code = GFn(Keys.fn(v) + " in " + c.name, pk, ret, f.isSuspend)
                gen(code) { FnGen(this, code, code, null, null).version(f, v) }
                Version(
                    g.ext!!.name,
                    if (c === f.parent) null else Keys.cls(c),
                    c.kind == ClassKind.INTERFACE,
                    depth(c),
                    code,
                )
            }
            .also { drain() }
    }

    /** The class of the extra object with the added fields. */
    fun addedCls(x: Extended): GCls =
        classes.getOrPut("added" to x.c) {
            GCls(Keys.cls(x.c) + ".<added>", null).also {
                for (f in x.added) {
                    if (f.isVolatile()) it.cells += it.nf
                    it.fieldIdx[f] = it.nf++
                }
            }
        }

    fun analyzeLater(f: IrFunction) {
        later.add(f)
    }

    fun analyze(
        node: Any,
        e: IrElement,
        ex: List<IrValueDeclaration> = emptyList(),
        also: List<IrElement> = emptyList(),
    ) {
        an.root(node, e, ex, also)
        while (later.isNotEmpty()) {
            val f = later.removeFirst()
            an.root(f, f)
        }
    }

    fun drain() {
        while (queue.isNotEmpty()) queue.removeFirst()()
    }

    fun later(f: () -> Unit) {
        queue.add(f)
    }

    fun gen(fn: GFn, b: () -> Unit) {
        queue.add {
            try {
                b()
            } catch (e: Unsupported) {
                fn.bad = e.message ?: "unsupported"
            } catch (e: Exception) {
                fn.bad =
                    "internal error: $e at ${e.stackTrace.firstOrNull { "at.quickme.overdub.compiler" in it.className }}"
            }
        }
    } // never link half a function

    /** Patch build only: is this native API reachable in the installed app? */
    var have: ((String) -> Boolean)? = null

    /** Hot reload: other keys for Compose groups, see [HotReload]. */
    var groupKeys: Map<IrConst, Int> = emptyMap()

    /** Hot reload: arguments of calls that need another look, see [HotReload]. */
    var callFlags: Map<IrConst, Int> = emptyMap()

    /** What the store build does not offer to updates, see [AbsentLibraries]. */
    var absent: AbsentLibraries? = null

    /**
     * Whether updates have this access. The store build has to answer like the update, otherwise
     * functions that did not change look changed.
     */
    fun offers(n: Native): Boolean = absent?.affects(n) != true && have?.invoke(n.key) != false

    /** Whether interpreted code of this file runs its start values first. */
    fun startsFile(f: IrFile): Boolean =
        f.hasInit() && offers(Native(Keys.touch(f), f, "touch", null))

    fun native(n: Native): Native = natives.getOrPut(n.key) { n }

    fun defaultOf(f: IrFunction, i: Int): IrExpression? {
        f.parameters[i].defaultValue?.let {
            return it.expression
        }
        if (f is IrSimpleFunction)
            for (o in f.allOverridden()) o.parameters.getOrNull(i)?.defaultValue?.let {
                return it.expression
            }
        return null
    }

    fun inlineTarget(e: IrCall): IrSimpleFunction? {
        val f = e.symbol.owner.real()
        // nobody but its own module sees the code of an inline function
        if (!f.isInline || isOther(f)) return null
        val t = if (isApp(f) && f.body != null) f else template(f) ?: return null
        return if (canInline(t)) t else null
    }

    /**
     * Our copy of an inline function of Kotlin or Compose. A library or a module without the plugin
     * can have one with the same name.
     */
    private fun template(f: IrSimpleFunction): IrSimpleFunction? {
        val from = (f.parent as? IrPackageFragment)?.packageFqName?.asString() ?: return null
        return if (COPIED.any { "$from.".startsWith(it) }) templates[tkey(f)] else null
    }

    fun tkey(f: IrSimpleFunction) =
        f.name.asString() +
            f.parameters.joinToString(",", "(", ")") { p ->
                if (p.type.isFunctionOrK()) {
                    val ta = (p.type as IrSimpleType).arguments
                    // these have overloads that differ only in what the lambda returns
                    val result =
                        if (f.name.asString().let { it.startsWith("flatMap") || it == "sumOf" })
                            ta.last().typeOrNull?.classOrNull?.owner?.name?.asString()
                        else null
                    "fn" + ta.size + (result?.let { ":$it" } ?: "")
                } else
                    ((p.type as? IrSimpleType)?.classifier as? IrClassSymbol)
                        ?.owner
                        ?.name
                        ?.asString() ?: "T"
            }

    fun IrType.isFunctionOrK() =
        isFunction() || isSuspendFunction() || isKFunction() || isKSuspendFunction()

    fun inlinableParam(f: IrFunction, i: Int): Boolean {
        val p = f.parameters[i]
        return p.type.isFunctionOrK() && !p.isNoinline && !p.type.isMarkedNullable()
    }

    private val canInl = LinkedHashMap<IrFunction, Boolean>()

    fun canInline(f: IrSimpleFunction): Boolean =
        canInl.getOrPut(f) {
            canInl[f] = false
            val ps =
                f.parameters.indices
                    .filter { inlinableParam(f, it) }
                    .map { f.parameters[it].symbol }
                    .toSet()
            var ok = true
            f.body!!.acceptVoid(
                object : IrVisitorVoid() {
                    var depth = 0

                    override fun visitElement(element: IrElement) {
                        element.acceptChildrenVoid(this)
                    }

                    override fun visitClass(declaration: IrClass) {
                        depth++
                        super.visitClass(declaration)
                        depth--
                    }

                    override fun visitFunction(declaration: IrFunction) {
                        depth++
                        super.visitFunction(declaration)
                        depth--
                    }

                    override fun visitFunctionExpression(expression: IrFunctionExpression) {
                        depth++
                        super.visitFunctionExpression(expression)
                        depth--
                    }

                    override fun visitGetValue(expression: IrGetValue) {
                        if (expression.symbol in ps) ok = false
                    }

                    override fun visitCall(expression: IrCall) {
                        val c = expression.symbol.owner
                        if (
                            depth == 0 &&
                                c.name.asString() == "invoke" &&
                                (expression.dispatchReceiver as? IrGetValue)?.symbol in ps
                        ) {
                            for (a in expression.arguments.drop(1)) a?.acceptVoid(this)
                            return
                        }
                        val t = inlineTarget(expression)
                        if (t != null) {
                            for ((i, a) in expression.arguments.withIndex()) {
                                val inlined = inlinableParam(t, i)
                                if (a is IrFunctionExpression && inlined)
                                    a.function.body?.acceptVoid(this)
                                else if (
                                    a !is IrGetValue || a.symbol !in ps || !inlined || depth != 0
                                )
                                    a?.acceptVoid(this)
                            }
                        } else super.visitCall(expression)
                    }
                }
            )
            ok
        }

    /** Compile a non-local app function. */
    fun function(f: IrFunction): GFn = if (isOther(f)) otherFn(f) else ownFunction(f)

    /** The code of [f] to write into a file, or one that says why there is none. */
    fun codeOf(f: IrFunction): GFn =
        try {
            function(f).also { drain() }
        } catch (e: Unsupported) {
            GFn(Keys.fn(f), emptyList(), 0, false).also { it.bad = e.message }
        }

    private fun ownFunction(f: IrFunction): GFn =
        appFns.getOrPut(f) {
            val body = f.body ?: no("no body: ${f.name}")
            if (body is IrSyntheticBody) no("synthetic ${f.name}")
            analyze(f, f)
            val g =
                GFn(
                    Keys.fn(f),
                    f.parameters.map { kindOf(it.type) },
                    if (f.isSusp) 0 else if (f is IrConstructor) 0 else kindOf(f.returnType),
                    f.isSusp,
                )
            appFns[f] = g
            gen(g) {
                FnGen(
                        this,
                        g,
                        f,
                        null,
                        f.parentClassOrNull?.takeIf { isInterp(it) }?.let { cls(it, emptyMap()) },
                    )
                    .function(f)
            }
            g
        }

    /**
     * On the JVM the interpreter gets an `object` for its start values on its own instead of from
     * the app: every use of `this` there is a read of the static field with the instance, and R8
     * can move such a read in front of the place where the field is set. The companion of an
     * interface can't be read from outside while it starts.
     */
    fun loadsItself(c: IrClass) =
        jvm && c.kind == ClassKind.OBJECT && c.parentClassOrNull?.isInterface != true

    /**
     * Compile an initializer expression or init block as a function of (this, constructor
     * params...).
     */
    fun initFn(
        name: String,
        owner: Any,
        e: IrElement,
        params: List<IrValueDeclaration>,
        ret: Int,
    ): GFn {
        analyze(owner, e, params)
        val g = GFn(name, params.map { kindOf(it.type) }, ret, false)
        gen(g) {
            val x = FnGen(this, g, owner, null, null)
            x.initClass = (owner as? IrDeclaration)?.parent as? IrClass
            if (params.isNotEmpty()) x.thisReg = 0
            for (p in params) x.bindParam(p.symbol, kindOf(p.type))
            x.start()
            x.initClass?.let { if (params.isNotEmpty() && loadsItself(it)) x.loadThis(it, e) }
            x.withNlr {
                if (e is IrExpression) {
                    ((owner as? IrProperty)?.backingField ?: owner as? IrField)?.let {
                        x.noRealEnumIn(it, e)
                    }
                    val d = x.tmp()
                    x.evTo(e, d, ret)
                    x.emit(if (ret == 0) Op.RTO else Op.RTP, d)
                } else {
                    for (s in (e as IrBody).statements) x.stmt(s)
                    x.emit(Op.RTU)
                }
            }
            x.finish()
        }
        return g
    }

    private val ctorFns = HashMap<Any, GFn>()

    private fun ctorOf(c: IrConstructor, name: String, self: Boolean, body: FnGen.() -> Unit): GFn =
        ctorFns.getOrPut(name to c) {
            val k = c.parentAsClass
            analyze(
                c,
                c,
                listOf(k.thisReceiver!!),
                k.declarations.mapNotNull {
                    when (it) {
                        is IrProperty -> it.backingField?.initializer?.expression
                        is IrField -> it.initializer?.expression
                        is IrAnonymousInitializer -> it.body
                        else -> null
                    }
                },
            )
            val g =
                GFn(
                    name + " " + Keys.fn(c),
                    (if (self) listOf(0) else emptyList()) + c.parameters.map { kindOf(it.type) },
                    0,
                    false,
                )
            gen(g) { FnGen(this, g, c, null, null).body() }
            g
        }

    /**
     * What a constructor of a native class does after it has called the super constructor, as a
     * function of (this, parameters...).
     */
    fun ctorInit(c: IrConstructor): GFn {
        val k = c.parentAsClass
        for (f in k.instanceFields()) if (
            f.initializer != null &&
                (f.type as? IrSimpleType)?.classOrNull?.owner?.isInsideCode() == true
        )
            no("${f.name} is an anonymous object without a declared type")
        return ctorOf(c, "init", true) { ctorInit(c) }
    }

    /**
     * Creates an object with a constructor that the installed app lacks: of a class that it has, or
     * of one that exists only in the update.
     */
    fun create(c: IrConstructor): GFn =
        when {
            isOther(c) -> other("new:" + Keys.fn(c), c.parameters.map { kindOf(it.type) }, 0, false)
            isInterp(c.parentAsClass) -> ctorOf(c, "make", false) { make(c) }
            else -> ctorOf(c, "new", false) { create(c) }
        }

    /** Whether only the update can create an object with this constructor. */
    fun createsItself(c: IrConstructor): Boolean =
        others.replaced(c.parentAsClass) ||
            (if (isOther(c)) others.find(c)?.sig == PATCH_ONLY
            else extended[c.parentAsClass]?.let { c !in it.entered } == true)

    private val suspending = HashMap<IrFunction, GFn>()

    /**
     * The inline function [f] for calls with a lambda that suspends. Kotlin allows that because it
     * copies the code of [f] to the call. Where that is not possible, such as in another module,
     * the call goes to this version, in which all lambdas are suspend functions.
     */
    fun suspending(f: IrFunction): GFn =
        suspending.getOrPut(f) {
            val name = "susp:" + Keys.fn(f)
            val pk = f.parameters.map { kindOf(it.type) }
            if (isOther(f)) return@getOrPut other(name, pk, 0, true)
            analyze(f, f)
            val g = GFn(name, pk, 0, true)
            gen(g) {
                val x = FnGen(this, g, f, null, null)
                x.suspending =
                    f.parameters.indices
                        .filter { inlinesLambda(f, it) }
                        .mapTo(HashSet()) { f.parameters[it].symbol }
                x.function(f)
            }
            g
        }

    /**
     * Whether the parameter [i] takes a lambda that may suspend although its type does not say so.
     */
    fun inlinesLambda(f: IrFunction, i: Int) =
        f.isInline &&
            inlinableParam(f, i) &&
            !f.parameters[i].isCrossinline &&
            !f.parameters[i].type.isSuspendFunction()

    private val defaultFns = HashMap<Pair<IrFunction, Int>, GFn>()

    /**
     * The value of a parameter that a call leaves out, as a function of all parameters. Modules
     * that call [f] do not see its default values.
     */
    fun defaultFn(f: IrFunction, i: Int): GFn =
        defaultFns.getOrPut(f to i) {
            val p = f.parameters[i]
            val pk = f.parameters.map { kindOf(it.type) }
            if (isOther(f))
                return@getOrPut other("default:${Keys.fn(f)}#$i", pk, kindOf(p.type), false)
            val e = p.defaultValue!!.expression
            analyze(f, f)
            val g = GFn("default ${p.name} of ${Keys.fn(f)}", pk, kindOf(p.type), false)
            gen(g) {
                val c = f.parentClassOrNull?.takeIf { isInterp(it) && f !is IrConstructor }
                val x = FnGen(this, g, p, null, c?.let { cls(it, emptyMap()) })
                for (q in f.parameters) x.bindParam(q.symbol, kindOf(q.type))
                f.dispatchReceiverParameter?.let { x.thisReg = f.parameters.indexOf(it) }
                x.initClass = f.parentClassOrNull?.takeIf { c == null }
                x.start()
                x.withNlr {
                    val d = x.tmp()
                    x.evTo(e, d, g.ret)
                    x.emit(if (g.ret == 0) Op.RTO else Op.RTP, d)
                }
                x.finish()
            }
            g
        }

    /** The function that says what the parameter is if a call leaves it out. */
    fun defaultOwner(f: IrFunction, i: Int): IrFunction? =
        (listOf(f) + (f as? IrSimpleFunction)?.allOverridden().orEmpty()).firstOrNull {
            it.parameters.getOrNull(i)?.defaultValue != null
        }

    fun cls(c: IrClass, ts: Map<IrTypeParameterSymbol, IrType>, inst: Any = c): GCls {
        val key: Any = if (ts.isEmpty()) c else inst to c
        classes[key]?.let {
            return it
        }
        val g = GCls(Keys.cls(c), c)
        classes[key] = g
        if (jvm && !clr) {
            if (c.isInsideCode()) {
                g.annotated = Annotations.of(c)?.let(::objectMessage)
                g.seen = Annotations.inside(c) { if (ts.isEmpty()) it else it.substitute(ts) }
            }
            g.annotated = g.annotated ?: typeTokens?.problem(c)
        }
        if (!isInterp(c)) no("class ${c.name} is native")
        val other = others.cls(c)?.takeIf { isOther(c) }
        if (other != null) g.ext = Ext("cls:" + Keys.cls(c))
        else an.free[c]?.let {} ?: run { if (!c.isInsideCode()) analyze(c, c) }
        val supC =
            c.superTypes
                .mapNotNull { it.classOrNull?.owner }
                .firstOrNull { it.kind != ClassKind.INTERFACE }
        val nativeSup = ArrayList<IrClass>()
        if (supC != null && isInterp(supC)) {
            g.sup = cls(supC, ts, inst)
            g.nf = g.sup!!.nf
            g.flags = g.sup!!.flags
        } else if (supC != null && !supC.symbol.owner.isAny() && c.kind != ClassKind.ENUM_CLASS)
            nativeSup.add(supC)
        for (s in c.superTypes) {
            val i = s.classOrNull?.owner ?: continue
            if (i.kind == ClassKind.INTERFACE) {
                if (isInterp(i)) g.ifaces.add(cls(i, ts, inst)) else nativeSup.add(i)
            }
        }
        fun natIfs(x: IrClass) {
            for (s in x.superTypes) {
                val i = s.classOrNull?.owner ?: continue
                if (i.kind == ClassKind.INTERFACE && !isInterp(i)) {
                    if (i !in nativeSup) nativeSup.add(i)
                } else if (isInterp(i)) natIfs(i)
            }
        }
        for (i in g.ifaces) natIfs(i.ir!!)
        g.sup?.ir?.let { natIfs(it) }
        if (c.kind == ClassKind.ENUM_CLASS) {
            g.flags = 3
            g.nf = 2
        }
        if (other != null) {
            g.nf = other.fields
            g.flags = other.flags
        } else fields(g, c)
        // The object that native code sees instead of an entry has to be comparable as well.
        if (g.flags and ENUM != 0 && nativeSup.isNotEmpty()) {
            fun with(more: List<IrClass>) = bridgeOf(null, mostDerived(nativeSup.toList() + more))
            val more = ofEntries()
            g.bridgeInNewApp = with(more)
            // Only an enum of the installed app has such a class there. The entries of a new one
            // can then not go where native code compares them, see `noRealEnum`. An app of beta.10
            // or before cannot save them, see [SavedState].
            listOf(more, more.take(1))
                .firstOrNull { have?.invoke(with(it)) != false }
                ?.let { nativeSup.addAll(it) }
        }
        if (
            c.kind != ClassKind.INTERFACE &&
                c.kind != ClassKind.ANNOTATION_CLASS &&
                nativeSup.isNotEmpty()
        ) {
            val root = nativeSup.firstOrNull { it.kind != ClassKind.INTERFACE }
            if (root != null) g.nativeRootArgs = true
            val ifs = mostDerived(nativeSup.filter { it.kind == ClassKind.INTERFACE })
            if (g.sup?.nativeRootArgs == true) {
                if (ifs.isNotEmpty() && ifs.any { i -> !g.sup!!.ir!!.isSubclassOf(i) })
                    no("${c.name}: new native interface below a native base class")
                g.nativeRootArgs = true
                g.nativeBridge = g.sup!!.nativeBridge
            } else g.nativeBridge = bridgeOf(root, ifs)
            g.also { bridgeInfo[g.nativeBridge!!] = Pair(root, ifs) }
        } else if (g.sup?.nativeBridge != null) {
            g.nativeBridge = g.sup!!.nativeBridge
            g.nativeRootArgs = g.sup!!.nativeRootArgs
        }
        if (other == null) later { methods(g, c, ts, inst) }
        return g
    }

    private fun fields(g: GCls, c: IrClass) {
        if (c.isInsideCode())
            for (cap in an.free[c].orEmpty()) if (cap !in g.caps) {
                g.caps.add(cap)
                g.fieldIdx[cap] = g.nf++
            }
        if (c.isInner) {
            val o = (c.parent as IrClass).thisReceiver!!.symbol
            if (o !in g.fieldIdx) {
                g.fieldIdx[o] = g.nf++
            }
        }
        for (d in c.declarations) {
            val fl = (d as? IrProperty)?.backingField ?: d as? IrField ?: continue
            if (fl.isVolatile()) g.cells += g.nf
            g.fieldIdx[fl.symbol] = g.nf++
        }
    }

    /** Set where an update is made. */
    internal var typeTokens: TypeTokens? = null

    /** `java.io.Serializable`, null where there is none. */
    internal var serializable: IrClass? = null

    /** What the entries of an enum with an interface are as well. */
    internal fun ofEntries(): List<IrClass> =
        listOfNotNull(builtIns.comparableClass.owner, serializable)

    /** Set where an update for Android is made. */
    internal var savedState: SavedState? = null

    var refs: (String, String) -> List<IrSimpleFunction> = { _, _ -> emptyList() }

    fun samCls(c: IrClass): GCls =
        classes.getOrPut("sam" to c) {
            val i = cls(c, emptyMap())
            fun nat(x: IrClass): Boolean =
                x.superTypes.any { s ->
                    s.classOrNull?.owner?.let { !it.isAny() && (!isInterp(it) || nat(it)) } == true
                }
            if (nat(c))
                no("lambda as ${c.name}, a new interface that extends one of the app or a library")
            val m = c.functions.single { it.modality == Modality.ABSTRACT }.real()
            val g = GCls(Keys.cls(c) + ".<lambda>", null)
            g.ifaces.add(i)
            g.nf = 1
            g.flags = SAM
            val pk = m.parameters.map { kindOf(it.type) }
            val f =
                GFn(
                    m.name.asString(),
                    pk,
                    if (m.isSuspend) 0 else kindOf(m.returnType),
                    m.isSuspend,
                )
            val x = FnGen(this, f, f, null, null)
            for (p in pk) x.tmp()
            val b = x.alloc(pk.size + 1)
            x.emit(Op.GFO, b, 0, 0)
            for (j in 1 until pk.size) x.conv(j, pk[j], b + j, 0)
            x.emit(if (m.isSuspend) Op.CALFS else Op.CALF, pk.size - 1, b)
            if (f.ret == 0) x.emit(Op.RTO, b)
            else {
                x.conv(b, 0, b, f.ret)
                x.emit(Op.RTP, b)
            }
            x.finish()
            g.methods[Keys.member(m)] = f
            for (o in m.allOverridden()) g.methods.getOrPut(Keys.member(o)) { adapt(f, o) }
            g
        }

    val bridgeInfo = LinkedHashMap<String, Pair<IrClass?, List<IrClass>>>()

    internal companion object {
        /**
         * [at.quickme.overdub.compiler.parts.OtherFunction.sig] of what the installed app lacks.
         */
        const val PATCH_ONLY = ":new"

        /** In [GCls.flags]: its objects are entries of an enum. */
        private const val ENUM = 2

        /** In [GCls.flags]: its objects are equal if they have the same function. */
        private const val SAM = 4

        fun mostDerived(interfaces: List<IrClass>) =
            interfaces.distinct().let { all ->
                all.filter { i -> all.none { o -> o !== i && o.isSubclassOf(i) } }
            }

        /** The name of the class whose objects native code sees for those of an update. */
        fun bridgeOf(root: IrClass?, interfaces: List<IrClass>) =
            "bridge:" +
                (root?.let { Keys.cls(it) } ?: "") +
                "|" +
                interfaces.map { Keys.cls(it) }.sorted().joinToString("|")

        /** The packages of the functions in our templates start with one of these. */
        private val COPIED =
            listOf("kotlin.", "kotlinx.", "androidx.compose.", "org.jetbrains.compose.")
    }

    val methodFns = LinkedHashMap<Any, GFn>()

    fun method(
        c: GCls,
        f: IrSimpleFunction,
        ts: Map<IrTypeParameterSymbol, IrType>,
        inst: Any,
    ): GFn =
        if (isOther(f)) otherFn(f)
        else
            methodFns.getOrPut(if (ts.isEmpty()) f else inst to f) {
                val g =
                    GFn(
                        Keys.fn(f),
                        f.parameters.map { kindOf(it.type) },
                        if (f.isSuspend) 0 else kindOf(f.returnType),
                        f.isSuspend,
                    )
                gen(g) { FnGen(this, g, f, null, c, ts, inst).function(f) }
                g
            }

    private fun methods(g: GCls, c: IrClass, ts: Map<IrTypeParameterSymbol, IrType>, inst: Any) {
        val fs =
            c.declarations.flatMap { d ->
                when (d) {
                    is IrSimpleFunction -> listOf(d)
                    is IrProperty -> listOfNotNull(d.getter, d.setter)
                    else -> emptyList()
                }
            }
        val ofEntry = if (g.flags and ENUM != 0 && g.sup == null) ofEntry(g) else emptyMap()
        for (f in fs) {
            val r = f.real()
            if (r.dispatchReceiverParameter == null) continue
            // An interface can have a `name`, too. An enum has these without any code.
            val own = ofEntry[r.name.asString()]
            if (own != null && r.parentAsClass.kotlinFqName.asString() == "kotlin.Enum") {
                for (o in f.allOverridden() - r) {
                    if (isInterp(o.parentAsClass) || isNewMember(o))
                        g.methods.getOrPut(Keys.member(o)) { adapt(own.value, o) }
                    else if (isInBridge(g, o)) g.bridge["bm:" + Keys.fn(o)] = own.value
                }
                continue
            }
            // The code of a Java class is not known here, only that there is some.
            val isJava = r.parentAsClass.isJavaClass() && r.modality != Modality.ABSTRACT
            if (!hasBody(r) && !isJava) continue
            if (!isInterp(r.parentAsClass)) {
                // a function of a native base class can be the version for an interface of the
                // patch
                for (o in f.allOverridden() + r) if (
                    (isNewMember(o) || o !== r && isInterp(o.parentAsClass)) &&
                        (hasBody(r) || !o.isFakeOverride)
                )
                    g.methods.getOrPut(Keys.member(o)) {
                        if (isNewMember(r)) adapt(function(r), o) else inherit(r, o)
                    }
                continue
            }
            val owner = if (r.parentAsClass === c) g else cls(r.parentAsClass, ts, inst)
            val m = method(owner, r, ts, inst)
            g.methods[Keys.member(r)] = m
            for (o in f.allOverridden()) {
                val oi = isInterp(o.parentAsClass)
                if (oi || isNewMember(o)) g.methods.getOrPut(Keys.member(o)) { adapt(m, o) }
                else {
                    g.bridge["bm:" + Keys.fn(o)] = m
                    lostEnum(r.returnType, o.returnType)?.let {
                        if (it.dependsOnApp) m.lacks = it.where(nameOf(r))
                        else m.bad = it.where(nameOf(r))
                    }
                    if (
                        jvm &&
                            (isApp(o.parentAsClass) || isOther(o.parentAsClass)) &&
                            o.isFakeOverride &&
                            o.parentAsClass.keeps(o.real())
                    )
                        m.bad =
                            "overrides a member that ${o.parentAsClass.name} inherits from a Java collection. Keep the inherited implementation or ship the override in the next store build"
                    val n = Keys.member(o)
                    if (n == "equals(kotlin.Any?)" || n == "hashCode()" || n == "toString()")
                        g.methods[n] = m
                    if (
                        o.name.asString() == "compareTo" &&
                            o.parentAsClass.kotlinFqName.asString() == "kotlin.Comparable"
                    ) {
                        g.methods["compareTo"] = m
                        g.flags = g.flags or 1
                    }
                }
            }
        }
    }

    /** A new enum may have to do without `Comparable` there. */
    private fun isInBridge(g: GCls, o: IrSimpleFunction): Boolean {
        val (_, interfaces) = bridgeInfo[g.nativeBridge ?: return false] ?: return false
        val c = o.parentAsClass
        return c.isAny() || interfaces.any { it.isSubclassOf(c) }
    }

    /** The members that every entry has, unless the enum has its own version. */
    private fun ofEntry(g: GCls): Map<String, Lazy<GFn>> {
        fun field(what: String, kind: Int, op: Int, at: Int) = lazy {
            GFn("$what of ${g.name}", listOf(0), kind, false).also {
                FnGen(this, it, it, null, null).apply {
                    val r = tmp()
                    emit(op, r, r, at)
                    emit(if (kind == 0) Op.RTO else Op.RTP, r)
                    finish()
                }
            }
        }
        val int = kindOf(builtIns.intType)
        val name = field("name", 0, Op.GFO, 0)
        val order = lazy {
            GFn("order of ${g.name}", listOf(0, 0), int, false).also {
                FnGen(this, it, it, null, null).apply {
                    val a = tmp()
                    val b = tmp()
                    emit(Op.GFP, a, a, 1)
                    emit(Op.GFP, b, b, 1)
                    emit(Op.SUB, a, a, b)
                    emit(Op.RTP, a)
                    finish()
                }
            }
        }
        return mapOf(
            "<get-name>" to name,
            "toString" to name,
            "<get-ordinal>" to field("ordinal", int, Op.GFP, 1),
            "compareTo" to order,
        )
    }

    /** Calls the native [r] where [o] is expected. */
    private fun inherit(r: IrSimpleFunction, o: IrSimpleFunction): GFn {
        val pk = o.parameters.map { kindOf(it.type) }
        val a =
            GFn(
                "inherited " + Keys.fn(r),
                pk,
                if (o.isSuspend) 0 else kindOf(o.returnType),
                o.isSuspend,
            )
        gen(a) {
            val x = FnGen(this, a, a, null, null)
            for (i in pk) x.tmp()
            x.pass(r)
            x.finish()
        }
        return a
    }

    private fun adapt(m: GFn, o: IrSimpleFunction): GFn {
        val pk = o.parameters.map { kindOf(it.type) }
        val ret = if (o.isSuspend) 0 else kindOf(o.returnType)
        if (pk == m.pk && ret == m.ret) return m
        val a = GFn(m.name + "~", pk, ret, m.suspend)
        val x = FnGen(this, a, a, null, null)
        val b = x.alloc(pk.size.coerceAtLeast(1))
        for (i in pk.indices) x.conv(i, pk[i], b + i, m.pk[i])
        x.op(if (m.suspend) Op.CALIS else Op.CALI, 'I', m, b)
        x.conv(b, m.ret, b, ret)
        x.emit(if (ret == 0) Op.RTO else Op.RTP, b)
        x.finish()
        return a
    }

    fun objStatic(c: IrClass): GStatic =
        statics.getOrPut(c) {
            val s = GStatic("obj:" + Keys.cls(c))
            if (isOther(c)) return@getOrPut s.also { it.ext = Ext(it.key) }
            val g = GFn("init ${c.name}", emptyList(), 0, false)
            s.init = g
            gen(g) {
                val x = FnGen(this, g, g, null, null)
                // What it calls while it starts can already use it by its name. On the JVM only as
                // soon as the constructor above it has run, so there its own constructor does this.
                val r =
                    x.newObjA(
                        c,
                        c.primaryConstructor ?: c.constructors.first(),
                        made = { if (!jvm) x.fix1(Op.SST, 'V', s, it) },
                        arg = { _, _, _ -> false },
                    )
                x.emit(Op.RTO, r)
                x.finish()
            }
            s
        }

    fun enumStatic(c: IrClass): GStatic =
        statics.getOrPut("enum" to c) {
            val s = GStatic("enum:" + Keys.cls(c))
            if (isOther(c)) return@getOrPut s.also { it.ext = Ext(it.key) }
            val g = GFn("enum ${c.kotlinFqName}", emptyList(), 0, false)
            s.init = g
            val es = c.declarations.filterIsInstance<IrEnumEntry>()
            analyze(c, c)
            gen(g) {
                val x = FnGen(this, g, g, null, cls(c, emptyMap()))
                val arr = x.tmp()
                val n = x.tmp()
                x.emit(Op.LDI, n, es.size)
                x.newArrayOfUpdate(arr, n, builtIns.arrayClass.typeWith(c.defaultType))
                x.fix1(Op.SST, 'V', s, arr)
                for ((i, e) in es.withIndex()) {
                    val ec = e.correspondingClass ?: c
                    val b = x.tmp()
                    x.emit2(Op.NEW, b, 'C', cls(ec, emptyMap()))
                    val t = x.tmp()
                    x.str(t, e.name.asString())
                    x.emit(Op.SFO, b, 0, t)
                    x.emit(Op.LDI, t, i)
                    x.emit(Op.SFP, b, 1, t)
                    val gc = cls(ec, emptyMap())
                    if (gc.nativeBridge != null) x.bridgeNew(gc, null, b)
                    x.emit(Op.LDI, t, i)
                    x.emit(Op.ASO, arr, t, b)
                    val ini = e.initializerExpression?.expression
                    var ie: IrExpression? = ini
                    if (ie is IrBlock) ie = ie.statements.last() as IrExpression
                    val ce = ie as IrFunctionAccessExpression
                    val ctor = ce.symbol.owner as IrConstructor
                    val tgt =
                        if (
                            e.correspondingClass != null &&
                                ctor.parentAsClass === c &&
                                e.correspondingClass!!.constructors.any()
                        )
                            e.correspondingClass!!.constructors.first()
                        else ctor
                    val args = if (tgt === ctor) ce else null
                    x.noRealEnum(ctor, emptyList()) { ce.arguments[it] }
                    x.callCtorOn(b, tgt) { args?.arguments?.getOrNull(it) }
                }
                x.emit(Op.RTO, arr)
                x.finish()
            }
            s
        }

    /**
     * Runs the initializers of a file once when an interpreted top-level function of it is called
     * directly, as the native call would.
     */
    fun touchStatic(file: IrFile): GStatic =
        wholeFile?.invoke(file)?.let { fileStatic(file, it) }
            ?: statics.getOrPut("touch" to file) {
                val s = GStatic(Keys.touch(file))
                s.init =
                    GFn("touch", emptyList(), 0, false).also {
                        val x = FnGen(this, it, it, null, null)
                        val r = x.tmp()
                        x.native(Native(Keys.touch(file), file, "touch", null), r)
                        x.emit(Op.NUL, r)
                        x.emit(Op.RTO, r)
                        x.finish()
                    }
                s
            }

    /**
     * Full patch: the top-level properties of a file that live in the patch. They start together,
     * in source order, at the first use of the file.
     */
    var wholeFile: ((IrFile) -> List<IrProperty>?)? = null
    /** Full patch: declarations whose objects can only come from the patch. */
    var moved: ((IrDeclaration) -> Boolean)? = null

    private fun fileStatic(file: IrFile, ps: List<IrProperty>): GStatic =
        statics.getOrPut("file" to file) {
            val s = GStatic("file:" + Keys.touch(file))
            val g =
                GFn(
                    "start of " + file.fileEntry.name.substringAfterLast('/'),
                    emptyList(),
                    0,
                    false,
                )
            s.init = g
            val inits = ps.mapNotNull { p ->
                p.backingField!!.initializer?.expression?.let {
                    p to initFn("init " + p.name, p, it, emptyList(), 0)
                }
            }
            gen(g) {
                val x = FnGen(this, g, g, null, null)
                val r = x.tmp()
                // The start values can already read and write all of them.
                for (p in ps) if (p.backingField!!.isVolatile()) {
                    x.emit(Op.NUL, r)
                    x.newCell(r)
                    x.fix1(Op.SST, 'V', propStatic(p), r)
                }
                for ((p, i) in inits) {
                    x.op(Op.CALI, 'I', i, r)
                    x.setStatic(p, r)
                }
                x.emit(Op.NUL, r)
                x.emit(Op.RTO, r)
                x.finish()
            }
            s
        }

    /**
     * Entry for a native call of an object's method: same parameters, but on the object of the
     * patch.
     */
    fun forwarder(c: IrClass, f: IrSimpleFunction): GFn {
        val pk = f.parameters.map { kindOf(it.type) }
        val a =
            GFn("to " + Keys.fn(f), pk, if (f.isSuspend) 0 else kindOf(f.returnType), f.isSuspend)
        val x = FnGen(this, a, a, null, null)
        for (i in pk) x.tmp()
        val b = x.alloc(pk.size.coerceAtLeast(1))
        x.emit2(Op.GST, b, 'V', objStatic(c))
        for (i in 1 until pk.size) x.conv(i, pk[i], b + i, pk[i])
        x.op(
            if (f.isSuspend) Op.CALIS else Op.CALI,
            'I',
            method(cls(c, emptyMap()), f, emptyMap(), Unit),
            b,
        )
        x.emit(if (a.ret == 0) Op.RTO else Op.RTP, b)
        x.finish()
        return a
    }

    fun propStatic(p: IrProperty): GStatic =
        statics.getOrPut(p) {
            val s = GStatic("prop:" + Keys.prop(p))
            val ini = p.backingField!!.initializer?.expression
            val wf = (p.parent as? IrFile)?.let { f -> wholeFile?.invoke(f)?.let { f to it } }
            s.init =
                if (wf != null)
                    GFn("start " + p.name, emptyList(), 0, false).also {
                        val x = FnGen(this, it, it, null, null)
                        val r = x.tmp()
                        x.emit2(Op.GST, r, 'V', fileStatic(wf.first, wf.second))
                        x.emit2(Op.GST, r, 'V', s)
                        x.emit(Op.RTO, r)
                        x.finish()
                    }
                else {
                    val isVolatile = p.backingField!!.isVolatile()
                    val first = ini?.let { initFn("init " + p.name, p, it, emptyList(), 0) }
                    if (first != null && !isVolatile) first
                    else
                        GFn(first?.name ?: "null", emptyList(), 0, false).also {
                            val x = FnGen(this, it, it, null, null)
                            val r = x.tmp()
                            if (first != null) x.op(Op.CALI, 'I', first, r) else x.emit(Op.NUL, r)
                            if (isVolatile) x.newCell(r)
                            x.emit(Op.RTO, r)
                            x.finish()
                        }
                }
            s
        }
}

fun IrClass.isAny() = kotlinFqName.asString() == "kotlin.Any"

/**
 * Compose fills omitted value-class arguments with a one-constant block of the value-class type.
 */
fun org.jetbrains.kotlin.ir.expressions.IrContainerExpression.isZero(): Boolean =
    statements.size == 1 &&
        (statements[0] as? org.jetbrains.kotlin.ir.expressions.IrConst)?.let {
            it.value != null && kindOf(it.type) != 0
        } == true &&
        type.classOrNull?.owner?.isValue == true &&
        !type.isMarkedNullable()
