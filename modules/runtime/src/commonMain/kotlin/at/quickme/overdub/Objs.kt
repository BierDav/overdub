@file:Suppress("UNCHECKED_CAST")

package at.quickme.overdub

import at.quickme.overdub.op.Op
import kotlin.concurrent.Volatile
import kotlin.coroutines.*
import kotlin.coroutines.intrinsics.*

/**
 * One interpreted function. pk/ret are value kinds: 0=ref 1=Boolean 2=Byte 3=Short 4=Char 5=Int
 * 6=Long 7=Float 8=Double.
 */
@OverdubInternalApi
class Fn(
    val name: String,
    val pk: ByteArray,
    val ret: Int,
    val nregs: Int,
    val suspend: Boolean,
    val code: IntArray,
    val handlers: IntArray,
    /** Holds the monitor of the first argument while it runs. */
    val sync: Boolean,
    /** Pairs of a position in [code] and a line of [file], each as the distance to the last one. */
    val lines: IntArray = IntArray(0),
) {
    lateinit var m: Module

    /** The source file, null if the update does not say it or nobody wrote the function. */
    var file: String? = null
        internal set

    var firstLine = 0
        internal set

    /** The name as in the source, with the place if it is known: `total (Cart.kt:12)`. */
    internal fun at(pc: Int): String {
        val short = name.substringBefore('(')
        if (file == null) return short
        var line = firstLine
        var at = 0
        for (i in lines.indices step 2) {
            at += lines[i]
            if (at > pc) break
            line += lines[i + 1]
        }
        return "$short ($file:$line)"
    }

    val allRef = pk.all { it.toInt() == 0 }
}

@OverdubInternalApi
class ICls(
    val id: Int,
    val name: String,
    val superId: Int,
    val ifaces: IntArray,
    val nf: Int,
    val flags: Int,
    val methods: IntArray,
    val bridge: IntArray,
    /** Its own `@Volatile` fields: these have a [Cell] in the place of the value. */
    val volatile: IntArray = IntArray(0),
) {
    lateinit var m: Module
    internal var cells = volatile
        private set

    internal fun inherit(sup: ICls) {
        if (sup.cells.isNotEmpty()) cells = sup.cells + cells
    }

    lateinit var vt: Array<Fn?>
    lateinit var supers: BooleanArray
    val bt = HashMap<Int, Fn>()
    /** Name as in the source: without the mark for patch classes. */
    val qn = name.removePrefix("local:").removeSuffix("'")
    val anon
        get() = qn.endsWith(">")

    val kls: Any by lazy(LazyThreadSafetyMode.PUBLICATION) { mkClass(this) }
}

/**
 * An object, an enum or a top-level value that exists only in the update.
 *
 * Kotlin promises that whoever uses one of them sees all that its initializer has done. [isReady]
 * is what carries that promise from one thread to another. Later writes of a `var` are ordinary
 * ones, as in native code.
 *
 * @param lock held while the initializer runs. Other threads wait for it, and the one that runs it
 *   sees the unfinished value.
 */
internal class Static(@kotlin.jvm.JvmField val init: Fn, @kotlin.jvm.JvmField val lock: Any) {
    @kotlin.jvm.JvmField @Volatile var isReady = false
    @kotlin.jvm.JvmField var v: Any? = null

    // the rest only with the lock
    private var isRunning = false
    private var failure: Throwable? = null

    /** Only native code starts a file of the app, and it knows itself how often. */
    private val isOfApp =
        init.code.let { it.size == TOUCH && it[0] == Op.CALN && it[3] == Op.NUL && it[5] == Op.RTO }

    fun get(): Any? {
        lockOn(lock)
        try {
            if (isReady || isRunning) return v
            failure?.let { throw failedBefore(name(), it) }
            isRunning = true
            try {
                v = Interp.invokeA(init, emptyArray())
                isReady = true
            } catch (t: Throwable) {
                v = null
                if (isOfApp) throw t
                failure = t
                throw failedNow(t)
            } finally {
                isRunning = false
            }
            return v
        } finally {
            lockOff(lock)
        }
    }

    /** A value that is set before anybody has asked for it needs no initializer any more. */
    fun set(value: Any?) {
        if (!isReady) {
            lockOn(lock)
            try {
                v = value
                if (!isRunning) isReady = true
            } finally {
                lockOff(lock)
            }
        } else v = value
    }

    private fun name(): String {
        val c = init.code
        // a companion starts with the class that it is in
        return if (c[0] == Op.NEW) init.m.classes[c[2]].qn.removeSuffix(".Companion")
        else init.name.substringAfter(' ')
    }

    private companion object {
        const val TOUCH = 7
    }
}

/** The value of a `@Volatile` property that exists only in the update. */
internal class Cell {
    @kotlin.jvm.JvmField @Volatile var o: Any? = null
    @kotlin.jvm.JvmField @Volatile var p = 0L
}

/** What the first use of something throws if its initializer has thrown [cause]. */
internal expect fun failedNow(cause: Throwable): Throwable

/** What every later use throws. [name] is almost what the JVM says. The initializer runs once. */
internal expect fun failedBefore(name: String, cause: Throwable): Throwable

@OverdubInternalApi
class Module(
    val hostId: String,
    val label: String,
    val strs: Array<String>,
    val longs: LongArray,
    val fns: Array<Fn>,
    val classes: Array<ICls>,
    val nKeys: Int,
    val sInit: IntArray,
    val entries: IntArray,
    val host: OverdubHost,
    val kEq: Int,
    val kHash: Int,
    val kStr: Int,
    val kCmp: Int,
) {
    var reinit = IntArray(0)
    var texts = emptyList<Text>()

    /** The names of the other modules that updates of this app can change. */
    var parts = emptyList<String>()
    var partIds = emptyList<String>()
        internal set

    /** Images, fonts and other files of Compose. */
    var files = emptyList<ResourceFile>()

    /** Hot reload: composable functions that look different than in the installed app. */
    var groups = emptyList<Group>()
    internal val statics: Array<Static>

    init {
        val locks = Array(sInit.size) { newLock() }
        statics =
            Array(sInit.size) { i ->
                val c = fns[sInit[i]].code
                // a value of a file that starts as a whole shares the lock of the file,
                // otherwise two threads could wait for each other
                val isOfFile = c.size > 5 && c[0] == Op.GST && c[3] == Op.GST && c[5] == i
                Static(fns[sInit[i]], locks[if (isOfFile) c[2] else i])
            }
    }

    /** With this one the app does the same as without any. */
    val isEmpty: Boolean
        get() = entries.isEmpty() && texts.isEmpty() && files.isEmpty()

    /** [Op.REPLACES], [Op.HAS_OWN], [Op.HAS_PARTS] and [Op.SAVES]. */
    var live = 0

    private val saved
        get() = if (live and Op.SAVES == 0) emptyList() else strs.last().split('\n')

    /** See [dropStateOfOtherVersions]. */
    internal val savedState
        get() = saved.firstOrNull().orEmpty()

    /** All entries of an enum of this update. */
    internal fun entriesOf(enum: String): Array<*>? =
        saved
            .drop(1)
            .firstOrNull { it.substringAfter(' ') == enum }
            ?.let { statics[it.substringBefore(' ').toInt()].get() as? Array<*> }

    fun link() {
        for (f in fns) f.m = this
        for (c in classes) { // classes are emitted supertypes first
            val sup = if (c.superId >= 0) classes[c.superId] else null
            c.m = this
            c.supers = BooleanArray(classes.size)
            c.supers[c.id] = true
            c.vt = arrayOfNulls(nKeys)
            for (i in c.ifaces) {
                val ic = classes[i]
                for (k in ic.supers.indices) if (ic.supers[k]) c.supers[k] = true
                for (k in ic.vt.indices) if (ic.vt[k] != null) c.vt[k] = ic.vt[k]
                c.bt.putAll(ic.bt)
            }
            if (sup != null) {
                c.inherit(sup)
                for (k in sup.supers.indices) if (sup.supers[k]) c.supers[k] = true
                for (k in sup.vt.indices) if (sup.vt[k] != null) c.vt[k] = sup.vt[k]
                c.bt.putAll(sup.bt)
            }
            for (i in c.methods.indices step 2) c.vt[c.methods[i]] = fns[c.methods[i + 1]]
            for (i in c.bridge.indices step 2) c.bt[c.bridge[i]] = fns[c.bridge[i + 1]]
        }
    }
}

internal class Ref(@kotlin.jvm.JvmField var o: Any?, @kotlin.jvm.JvmField var p: Long)

/**
 * Generated by the compiler plugin into the app: direct native calls, args are read from the
 * interpreter registers. Every module that updates can change has one. An update knows only that of
 * the module that starts the app, which leads to the others.
 */
abstract class OverdubHost {
    abstract val hostId: String
    @OverdubCompilerApi abstract val nFns: Int

    /** Generated only for apps that take universal updates. */
    @OverdubCompilerApi
    open val inventory: String
        get() = ""

    /** The family for portable previews, or the exact build ID for a host without one. */
    @OverdubCompilerApi
    val updateTarget: String by lazy {
        when {
            inventory.isEmpty() -> hostId
            inventory.startsWith('@') -> inventory.drop(1).substringBefore(' ')
            else -> inventory.substringBefore('\n')
        }
    }

    /** SHA-256 of the external inventory. Null when local linking needs no extra file. */
    @OverdubCompilerApi
    val inventoryHash: String? by lazy {
        inventory.takeIf { it.startsWith('@') }?.substringAfter(' ')
    }

    /** The name of this module, empty for the one that starts the app. */
    @OverdubCompilerApi
    open val part: String
        get() = ""

    /** The other modules that this one is compiled against and that updates can change, too. */
    @OverdubCompilerApi
    open val uses: List<OverdubHost>
        get() = emptyList()

    /** The keys of `overdub { publicKeys }` in the build file. */
    open val publicKeys: List<String>
        get() = emptyList()

    /**
     * The public key of `overdub dev` on the computer that built this app. Null in an app without
     * hot reload.
     */
    open val devServer: String?
        get() = null

    /** The place of this module in [parts]. Only an update needs it. */
    internal var number = 0
        private set

    private var all: List<OverdubHost>? = null

    /**
     * All modules of the app that updates can change, this one first. The upper bits of a number in
     * an update are an index in here, see [Op.PART].
     */
    internal val parts: List<OverdubHost>
        get() = all ?: collect().also { all = it }

    private fun collect(): List<OverdubHost> {
        val found = LinkedHashMap<String, OverdubHost>()
        val open = ArrayDeque(uses)
        while (open.isNotEmpty()) {
            val host = open.removeFirst()
            if (found.put(host.part, host) == null) open.addAll(host.uses)
        }
        val others = found.values.sortedBy { it.part }
        others.forEachIndexed { i, host -> host.number = i + 1 }
        return listOf(this) + others
    }

    @OverdubCompilerApi abstract fun call(id: Int, o: Array<Any?>, p: LongArray, b: Int)

    @OverdubCompilerApi
    abstract suspend fun callS(id: Int, o: Array<Any?>, p: LongArray, b: Int): Any?

    /** Whether [text] works in this module. */
    @OverdubCompilerApi
    open val takesTexts: Boolean
        get() = false

    /** Gives Compose a text that is not in the files of the app. */
    @OverdubCompilerApi
    open fun text(path: String, offset: Long, size: Long, record: ByteArray) {
        throw PatchError("this app cannot take texts from a patch")
    }
}

/** A text resource of the patch, stored under a [path] that no file of the app has. */
@OverdubInternalApi
class Text(val path: String, val offset: Long, val size: Long, val record: ByteArray)

/**
 * A composable function that looks different than in the installed app, for hot reload.
 *
 * @property key its Compose group
 * @property entry its number in the installed app, -1 if it is new
 * @property code hash of all changes that it shows; the same in two updates that look alike
 * @property slots hash of the values it remembers and of its groups. As long as this stays the
 *   same, the function can continue with its state.
 * @property installedSlots the same for the installed app, 0 if the function is new
 * @property calls the arguments in calls of other composable functions, each with a hash
 * @property installedCalls the same for the installed app
 */
@OverdubInternalApi
class Group(
    val key: Int,
    val entry: Int,
    val code: Long,
    val slots: Long,
    val installedSlots: Long,
    val calls: Map<Int, Int>,
    val installedCalls: Map<Int, Int>,
)

@OverdubCompilerApi
interface IObj {
    fun overdubH(): IO
}

/**
 * Instance of a class that exists only in the patch. If it has native supertypes, a generated
 * bridge object is `self`.
 */
@OverdubCompilerApi
open class IO(@kotlin.jvm.JvmField val c: ICls, @kotlin.jvm.JvmField val m: Module) : IObj {
    @kotlin.jvm.JvmField val f: Array<Any?> = arrayOfNulls(c.nf)
    @kotlin.jvm.JvmField val q: LongArray = LongArray(c.nf)

    init {
        for (i in c.cells) f[i] = Cell()
    }

    override fun overdubH() = this

    fun idHash(): Int = super.hashCode()

    override fun equals(other: Any?): Boolean {
        val fn = c.vt[m.kEq] ?: return this === other || isFunction && isSameFunction(other)
        return Interp.invoke(fn, this, other) as Boolean
    }

    override fun hashCode(): Int {
        val fn = c.vt[m.kHash] ?: return if (isFunction) f[0].hashCode() else super.hashCode()
        return Interp.invoke(fn, this) as Int
    }

    /** Of a `fun interface`, as in `Listener(this::onEvent)`. */
    private val isFunction
        get() = c.flags and 4 != 0

    /** Each module of an update has a class of its own for the same interface. */
    private fun isSameFunction(other: Any?) =
        other is IO && other.c.name == c.name && other.f[0] == f[0]

    override fun toString(): String {
        val fn = c.vt[m.kStr]
        if (fn != null) return Interp.invoke(fn, this) as String
        return if (c.flags and 2 != 0) f[0] as String
        else c.qn + "@" + super.hashCode().toString(16)
    }
}

/** Enum entries and other Comparable patch classes without native supertypes. */
internal open class IOC(c: ICls, m: Module) : IO(c, m), Comparable<Any?> {
    override fun compareTo(other: Any?): Int {
        val fn = c.vt[m.kCmp]
        return if (fn != null) Interp.invoke(fn, this, other) as Int
        else (q[1] - (other as IObj).overdubH().q[1]).toInt()
    }
}

// Called from generated bridge classes.
@OverdubCompilerApi fun overdubHas(h: IO, id: Int): Boolean = h.c.bt[id] != null

@OverdubCompilerApi
fun overdubBridge(h: IO, id: Int, vararg a: Any?): Any? =
    Interp.invokeA(
        h.c.bt[id]
            ?: throw IllegalStateException("abstract method $id not implemented in ${h.c.qn}"),
        a as Array<Any?>,
    )

@OverdubCompilerApi
suspend fun overdubBridgeS(h: IO, id: Int, vararg a: Any?): Any? {
    val fn = h.c.bt[id]!!
    return suspendCoroutineUninterceptedOrReturn { c ->
        Interp.startS(fn, a as Array<Any?>, null, null, c)
    }
}

// Called from generated bridge classes in a module that does not start the app.
@OverdubCompilerApi fun overdubId(host: OverdubHost, id: Int): Int = host.number shl Op.PART or id

/** [overdubCheckAny] in such a module. */
@OverdubCompilerApi
fun overdubCheckAnyIn(host: OverdubHost, first: Int, last: Int): Boolean {
    val n = host.number
    if (n == 0) return false
    val t = overdubTabs?.get(n)
    return overdubSeenIn != null || t != null && hasAny(t, first, last)
}

// Called from the entry checks of such a module.
@OverdubCompilerApi
fun overdubCheckIn(host: OverdubHost, id: Int): Boolean {
    val n = host.number
    // no update has asked for this module yet
    if (n == 0) return false
    overdubSeenIn?.get(n)?.set(id, true)
    val t = overdubTabs
    return t != null && t[n][id] != null
}

@OverdubCompilerApi
fun overdubCallIn(host: OverdubHost, id: Int, vararg a: Any?): Any? =
    Interp.invokeA(entered(host.number, id), a as Array<Any?>)

@OverdubCompilerApi
suspend fun overdubCallInS(host: OverdubHost, id: Int, vararg a: Any?): Any? {
    val fn = entered(host.number, id)
    return suspendCoroutineUninterceptedOrReturn { c ->
        Interp.startS(fn, a as Array<Any?>, null, null, c)
    }
}

// Called from the module that starts the app, for numbers of the others.
@OverdubCompilerApi
fun overdubPart(host: OverdubHost, id: Int, o: Array<Any?>, p: LongArray, b: Int) =
    host.parts[id ushr Op.PART].call(id and Op.IN_PART, o, p, b)

@OverdubCompilerApi
suspend fun overdubPartS(
    host: OverdubHost,
    id: Int,
    o: Array<Any?>,
    p: LongArray,
    b: Int,
): Any? = host.parts[id ushr Op.PART].callS(id and Op.IN_PART, o, p, b)

/** The JVM limits the size of one string constant. */
@OverdubCompilerApi fun overdubInventory(vararg pieces: String): String = pieces.joinToString("")

/** For the generated [OverdubHost.uses]. */
@OverdubCompilerApi fun overdubHosts(vararg hosts: OverdubHost): List<OverdubHost> = hosts.asList()

// Called from the entry checks.
@OverdubCompilerApi
fun overdubCall(id: Int, vararg a: Any?): Any? = Interp.invokeA(entered(0, id), a as Array<Any?>)

@OverdubCompilerApi
suspend fun overdubCallS(id: Int, vararg a: Any?): Any? {
    val fn = entered(0, id)
    return suspendCoroutineUninterceptedOrReturn { c ->
        Interp.startS(fn, a as Array<Any?>, null, null, c)
    }
}

// Register accessors for generated thunks.
@OverdubCompilerApi fun overdubZ(p: LongArray, i: Int): Boolean = p[i] != 0L

@OverdubCompilerApi fun overdubB(p: LongArray, i: Int): Byte = p[i].toByte()

@OverdubCompilerApi fun overdubS(p: LongArray, i: Int): Short = p[i].toShort()

@OverdubCompilerApi fun overdubC(p: LongArray, i: Int): Char = p[i].toInt().toChar()

@OverdubCompilerApi fun overdubI(p: LongArray, i: Int): Int = p[i].toInt()

@OverdubCompilerApi fun overdubJ(p: LongArray, i: Int): Long = p[i]

@OverdubCompilerApi fun overdubF(p: LongArray, i: Int): Float = Float.fromBits(p[i].toInt())

@OverdubCompilerApi fun overdubD(p: LongArray, i: Int): Double = Double.fromBits(p[i])

@OverdubCompilerApi fun overdubO(o: Array<Any?>, i: Int): Any? = o[i]

@OverdubCompilerApi
fun overdubRZ(p: LongArray, i: Int, v: Boolean) {
    p[i] = if (v) 1L else 0L
}

@OverdubCompilerApi
fun overdubRB(p: LongArray, i: Int, v: Byte) {
    p[i] = v.toLong()
}

@OverdubCompilerApi
fun overdubRS(p: LongArray, i: Int, v: Short) {
    p[i] = v.toLong()
}

@OverdubCompilerApi
fun overdubRC(p: LongArray, i: Int, v: Char) {
    p[i] = v.code.toLong()
}

@OverdubCompilerApi
fun overdubRI(p: LongArray, i: Int, v: Int) {
    p[i] = v.toLong()
}

@OverdubCompilerApi
fun overdubRJ(p: LongArray, i: Int, v: Long) {
    p[i] = v
}

@OverdubCompilerApi
fun overdubRF(p: LongArray, i: Int, v: Float) {
    p[i] = v.toRawBits().toLong()
}

@OverdubCompilerApi
fun overdubRD(p: LongArray, i: Int, v: Double) {
    p[i] = v.toRawBits()
}

@OverdubCompilerApi
fun overdubRO(o: Array<Any?>, i: Int, v: Any?) {
    o[i] = v
}

/** Non-local return / break out of a lambda that a native inline function calls. */
internal class NLR(val token: Any?, val target: Int) : Throwable(null, null)

internal abstract class Clo(
    @kotlin.jvm.JvmField val fn: Fn,
    @kotlin.jvm.JvmField val co: Array<Any?>,
    @kotlin.jvm.JvmField val cp: LongArray,
    val refKey: String?,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            (refKey != null &&
                other is Clo &&
                other.refKey == refKey &&
                co.contentEquals(other.co) &&
                cp.contentEquals(other.cp))

    override fun hashCode(): Int =
        if (refKey == null) super.hashCode() else refKey.hashCode() * 31 + co.contentHashCode()

    override fun toString(): String =
        if (refKey != null) "fun ${refKey.substringBefore('~')}" else "lambda ${fn.name}"
}

// Small helpers the patch compiler calls like any other native function.
@OverdubCompilerApi fun spreadNew(): Any = ArrayList<Any?>()

@OverdubCompilerApi
fun spreadAdd(l: Any?, v: Any?) {
    (l as ArrayList<Any?>).add(v)
}

@OverdubCompilerApi
fun spreadAll(l: Any?, a: Any?) {
    val t = l as ArrayList<Any?>
    if (a is Array<*>) t.addAll(a)
    else if (a is Collection<*>) t.addAll(a)
    else {
        val n = Interp.alen(a)
        val k = arrKind(a)
        for (i in 0 until n) t.add(Interp.box(k, Interp.aget(k, a, i)))
    }
}

@OptIn(ExperimentalUnsignedTypes::class)
@OverdubCompilerApi
fun unsignedArr(l: Any?, k: Int): Any {
    val t = l as ArrayList<Any?>
    return when (k) {
        0 -> UByteArray(t.size) { t[it] as UByte }
        1 -> UShortArray(t.size) { t[it] as UShort }
        2 -> UIntArray(t.size) { t[it] as UInt }
        else -> ULongArray(t.size) { t[it] as ULong }
    }
}

@OverdubCompilerApi fun spreadSize(l: Any?): Int = (l as ArrayList<Any?>).size

@OverdubCompilerApi
fun spreadFill(l: Any?, a: Any?) {
    val t = l as ArrayList<Any?>
    if (a is Array<*>) {
        val x = a as Array<Any?>
        for (i in t.indices) x[i] = t[i]
    } else {
        val k = arrKind(a)
        for (i in t.indices) Interp.aset(k, a, i, Interp.unbox(k, t[i]))
    }
}

private fun arrKind(a: Any?): Int =
    when (a) {
        is BooleanArray -> 1
        is ByteArray -> 2
        is ShortArray -> 3
        is CharArray -> 4
        is IntArray -> 5
        is LongArray -> 6
        is FloatArray -> 7
        is DoubleArray -> 8
        else -> 0
    }

/** Whether the class of [a] exists only in the patch. */
@OverdubCompilerApi fun ofPatch(a: Any?): Boolean = a is IObj

@OverdubCompilerApi fun enumCopy(a: Any?): Any = (a as Array<Any?>).copyOf()

@OverdubCompilerApi fun enumList(a: Any?): Any = (a as Array<Any?>).toList()

@OverdubCompilerApi
fun enumByName(a: Any?, n: String): Any =
    (a as Array<Any?>).firstOrNull { (it as IObj).overdubH().f[0] == n }
        ?: throw badEnum(
            (a.firstOrNull() as? IObj)?.overdubH()?.let {
                (if (it.c.superId >= 0) it.m.classes[it.c.superId] else it.c).qn
            } ?: "?",
            n,
        )

@OverdubCompilerApi fun identityHash(a: Any?): Int = (a as? IObj)?.overdubH()?.idHash() ?: 0

@OverdubCompilerApi
fun identityString(a: Any?): String =
    (a as IObj).overdubH().let { it.c.qn + "@" + it.idHash().toString(16) }

@OverdubCompilerApi fun identityEquals(a: Any?, b: Any?): Boolean = a === b

@OverdubCompilerApi
fun ieeeEq(a: Any?, b: Any?): Boolean =
    if (a is Double && b is Double) a == b
    else if (a is Float && b is Float) a == b
    else if (a is Double && b is Float) a == b.toDouble()
    else if (a is Float && b is Double) a.toDouble() == b else a == b

@OverdubCompilerApi fun mkUInt(v: Int): UInt = v.toUInt()

@OverdubCompilerApi fun mkULong(v: Long): ULong = v.toULong()

@OverdubCompilerApi fun mkUByte(v: Long): UByte = v.toUByte()

@OverdubCompilerApi fun mkUShort(v: Long): UShort = v.toUShort()

@OverdubCompilerApi
fun arrString(a: Any?): String =
    if (a is Array<*>) a.contentToString()
    else if (a == null) "null"
    else {
        val k = arrKind(a)
        (0 until Interp.alen(a)).joinToString(", ", "[", "]") {
            Interp.box(k, Interp.aget(k, a, it)).toString()
        }
    }

@OverdubCompilerApi
fun arrHash(a: Any?): Int =
    if (a is Array<*>) a.contentHashCode()
    else if (a == null) 0
    else {
        val k = arrKind(a)
        var h = 1
        for (i in 0 until Interp.alen(a)) h =
            h * 31 + Interp.box(k, Interp.aget(k, a, i)).hashCode()
        h
    }
