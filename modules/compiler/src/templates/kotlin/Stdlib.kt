@file:Suppress("NOTHING_TO_INLINE", "unused", "UNCHECKED_CAST")

// Bodies of small stdlib inline functions, so that the patch compiler can inline them (needed for
// suspend calls and
// non-local returns inside the lambda, and faster). Compiled into the app module; never called
// natively.
package at.quickme.overdub.templates

import kotlin.collections.*
import kotlin.jvm.JvmName

inline fun <T, R> T.let(block: (T) -> R): R = block(this)

inline fun <T, R> T.run(block: T.() -> R): R = block(this)

inline fun <R> run(block: () -> R): R = block()

inline fun <T, R> with(receiver: T, block: T.() -> R): R = receiver.block()

inline fun <T> T.apply(block: T.() -> Unit): T {
    block(this)
    return this
}

inline fun <T> T.also(block: (T) -> Unit): T {
    block(this)
    return this
}

inline fun <T> T.takeIf(predicate: (T) -> Boolean): T? = if (predicate(this)) this else null

inline fun <T> T.takeUnless(predicate: (T) -> Boolean): T? = if (!predicate(this)) this else null

inline fun repeat(times: Int, action: (Int) -> Unit) {
    for (index in 0 until times) action(index)
}

inline fun <T> Iterable<T>.forEach(action: (T) -> Unit) {
    for (element in this) action(element)
}

inline fun <T> Array<out T>.forEach(action: (T) -> Unit) {
    for (element in this) action(element)
}

inline fun IntArray.forEach(action: (Int) -> Unit) {
    for (element in this) action(element)
}

inline fun <K, V> Map<out K, V>.forEach(action: (Map.Entry<K, V>) -> Unit) {
    for (element in this.entries) action(element)
}

inline fun CharSequence.forEach(action: (Char) -> Unit) {
    for (i in 0 until length) action(this[i])
}

inline fun <T> Iterable<T>.forEachIndexed(action: (Int, T) -> Unit) {
    var index = 0
    for (item in this) action(index++, item)
}

inline fun <T> Array<out T>.forEachIndexed(action: (Int, T) -> Unit) {
    var index = 0
    for (item in this) action(index++, item)
}

inline fun <T, R> Iterable<T>.map(transform: (T) -> R): List<R> {
    val d = ArrayList<R>()
    for (item in this) d.add(transform(item))
    return d
}

inline fun <T, R> Array<out T>.map(transform: (T) -> R): List<R> {
    val d = ArrayList<R>(size)
    for (item in this) d.add(transform(item))
    return d
}

inline fun <T, R> Iterable<T>.mapIndexed(transform: (Int, T) -> R): List<R> {
    val d = ArrayList<R>()
    var index = 0
    for (item in this) d.add(transform(index++, item))
    return d
}

inline fun <T, R : Any> Iterable<T>.mapNotNull(transform: (T) -> R?): List<R> {
    val d = ArrayList<R>()
    for (item in this) {
        val r = transform(item)
        if (r != null) d.add(r)
    }
    return d
}

inline fun <T> Iterable<T>.filter(predicate: (T) -> Boolean): List<T> {
    val d = ArrayList<T>()
    for (element in this) if (predicate(element)) d.add(element)
    return d
}

inline fun <T> Iterable<T>.filterNot(predicate: (T) -> Boolean): List<T> {
    val d = ArrayList<T>()
    for (element in this) if (!predicate(element)) d.add(element)
    return d
}

inline fun <T> Iterable<T>.any(predicate: (T) -> Boolean): Boolean {
    for (element in this) if (predicate(element)) return true
    return false
}

inline fun <T> Iterable<T>.all(predicate: (T) -> Boolean): Boolean {
    for (element in this) if (!predicate(element)) return false
    return true
}

inline fun <T> Iterable<T>.none(predicate: (T) -> Boolean): Boolean {
    for (element in this) if (predicate(element)) return false
    return true
}

inline fun <T> Iterable<T>.count(predicate: (T) -> Boolean): Int {
    var c = 0
    for (element in this) if (predicate(element)) c++
    return c
}

inline fun <T> Iterable<T>.firstOrNull(predicate: (T) -> Boolean): T? {
    for (element in this) if (predicate(element)) return element
    return null
}

inline fun <T> Iterable<T>.find(predicate: (T) -> Boolean): T? {
    for (element in this) if (predicate(element)) return element
    return null
}

inline fun <T> List<T>.indexOfFirst(predicate: (T) -> Boolean): Int {
    var index = 0
    for (item in this) {
        if (predicate(item)) return index
        index++
    }
    return -1
}

inline fun <T, R> Iterable<T>.fold(initial: R, operation: (R, T) -> R): R {
    var acc = initial
    for (element in this) acc = operation(acc, element)
    return acc
}

inline fun <K, V> MutableMap<K, V>.getOrPut(key: K, defaultValue: () -> V): V {
    val value = get(key)
    return if (value == null) {
        val answer = defaultValue()
        put(key, answer)
        answer
    } else value
}

inline fun max(a: Int, b: Int): Int = if (a >= b) a else b

inline fun min(a: Int, b: Int): Int = if (a <= b) a else b

inline fun <T> List<T>.last(predicate: (T) -> Boolean): T {
    var i = size - 1
    while (i >= 0) {
        val e = this[i]
        if (predicate(e)) return e
        i--
    }
    throw NoSuchElementException("List contains no element matching the predicate.")
}

inline fun <reified T> overdubArray(size: Int, init: (Int) -> T): Array<T> {
    val a = arrayOfNulls<T>(size)
    for (i in 0 until size) a[i] = init(i)
    return a as Array<T>
}

inline fun overdubIntArray(size: Int, init: (Int) -> Int): IntArray {
    val a = IntArray(size)
    for (i in 0 until size) a[i] = init(i)
    return a
}

inline fun overdubLongArray(size: Int, init: (Int) -> Long): LongArray {
    val a = LongArray(size)
    for (i in 0 until size) a[i] = init(i)
    return a
}

inline fun overdubByteArray(size: Int, init: (Int) -> Byte): ByteArray {
    val a = ByteArray(size)
    for (i in 0 until size) a[i] = init(i)
    return a
}

inline fun overdubShortArray(size: Int, init: (Int) -> Short): ShortArray {
    val a = ShortArray(size)
    for (i in 0 until size) a[i] = init(i)
    return a
}

inline fun overdubCharArray(size: Int, init: (Int) -> Char): CharArray {
    val a = CharArray(size)
    for (i in 0 until size) a[i] = init(i)
    return a
}

inline fun overdubBooleanArray(size: Int, init: (Int) -> Boolean): BooleanArray {
    val a = BooleanArray(size)
    for (i in 0 until size) a[i] = init(i)
    return a
}

inline fun overdubFloatArray(size: Int, init: (Int) -> Float): FloatArray {
    val a = FloatArray(size)
    for (i in 0 until size) a[i] = init(i)
    return a
}

inline fun overdubDoubleArray(size: Int, init: (Int) -> Double): DoubleArray {
    val a = DoubleArray(size)
    for (i in 0 until size) a[i] = init(i)
    return a
}

inline operator fun <T> Lazy<T>.getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T =
    value

inline fun <K, V> Iterable<K>.associateWith(valueSelector: (K) -> V): Map<K, V> {
    val d = LinkedHashMap<K, V>()
    for (element in this) d.put(element, valueSelector(element))
    return d
}

inline fun <T, K> Iterable<T>.associateBy(keySelector: (T) -> K): Map<K, T> {
    val d = LinkedHashMap<K, T>()
    for (element in this) d.put(keySelector(element), element)
    return d
}

inline fun <T, K, V> Iterable<T>.associate(transform: (T) -> Pair<K, V>): Map<K, V> {
    val d = LinkedHashMap<K, V>()
    for (element in this) {
        val p = transform(element)
        d.put(p.first, p.second)
    }
    return d
}

inline fun <T, K> Iterable<T>.groupBy(keySelector: (T) -> K): Map<K, List<T>> {
    val d = LinkedHashMap<K, ArrayList<T>>()
    for (element in this) {
        val k = keySelector(element)
        var l = d.get(k)
        if (l == null) {
            l = ArrayList<T>()
            d.put(k, l)
        }
        l.add(element)
    }
    return d
}

inline fun <R> runCatching(block: () -> R): Result<R> =
    try {
        Result.success(block())
    } catch (e: Throwable) {
        Result.failure(e)
    }

inline fun <T, R> T.runCatching(block: T.() -> R): Result<R> =
    try {
        Result.success(block())
    } catch (e: Throwable) {
        Result.failure(e)
    }

inline fun <R, T : R> Result<T>.getOrElse(onFailure: (Throwable) -> R): R {
    val e = exceptionOrNull()
    return if (e == null) getOrNull() as T else onFailure(e)
}

inline fun <T> Result<T>.onFailure(action: (Throwable) -> Unit): Result<T> {
    val e = exceptionOrNull()
    if (e != null) action(e)
    return this
}

inline fun <T> Result<T>.onSuccess(action: (T) -> Unit): Result<T> {
    if (isSuccess) action(getOrNull() as T)
    return this
}

inline fun <T, R> Result<T>.map(transform: (T) -> R): Result<R> {
    val e = exceptionOrNull()
    return if (e == null) Result.success(transform(getOrNull() as T)) else Result.failure(e)
}

inline fun <T, R> Result<T>.mapCatching(transform: (T) -> R): Result<R> {
    val e = exceptionOrNull()
    return if (e == null)
        try {
            Result.success(transform(getOrNull() as T))
        } catch (x: Throwable) {
            Result.failure(x)
        }
    else Result.failure(e)
}

inline fun <R, T : R> Result<T>.recover(transform: (Throwable) -> R): Result<R> {
    val e = exceptionOrNull()
    return if (e == null) this else Result.success(transform(e))
}

inline fun <R, T> Result<T>.fold(onSuccess: (T) -> R, onFailure: (Throwable) -> R): R {
    val e = exceptionOrNull()
    return if (e == null) onSuccess(getOrNull() as T) else onFailure(e)
}

inline fun <T> Iterable<T>.first(predicate: (T) -> Boolean): T {
    for (element in this) if (predicate(element)) return element
    throw NoSuchElementException("Collection contains no element matching the predicate.")
}

inline fun <T> Iterable<T>.partition(predicate: (T) -> Boolean): Pair<List<T>, List<T>> {
    val a = ArrayList<T>()
    val b = ArrayList<T>()
    for (element in this) if (predicate(element)) a.add(element) else b.add(element)
    return Pair(a, b)
}

inline fun <T : AutoCloseable?, R> T.use(block: (T) -> R): R {
    var e: Throwable? = null
    try {
        return block(this)
    } catch (x: Throwable) {
        e = x
        throw x
    } finally {
        if (this != null) {
            if (e == null) close()
            else
                try {
                    close()
                } catch (c: Throwable) {
                    e.addSuppressed(c)
                }
        }
    }
}

suspend inline fun <T> kotlinx.coroutines.sync.Mutex.withLock(
    owner: Any? = null,
    action: () -> T,
): T {
    lock(owner)
    try {
        return action()
    } finally {
        unlock(owner)
    }
}

suspend inline fun <E> kotlinx.coroutines.channels.ReceiveChannel<E>.consumeEach(
    action: (E) -> Unit
) {
    var cause: Throwable? = null
    try {
        for (e in this) action(e)
    } catch (e: Throwable) {
        cause = e
        throw e
    } finally {
        cancel(
            cause?.let {
                it as? kotlinx.coroutines.CancellationException
                    ?: kotlinx.coroutines.CancellationException(
                        "Channel was consumed, consumer had failed",
                        it,
                    )
            }
        )
    }
}

suspend inline fun <T> kotlinx.coroutines.sync.Semaphore.withPermit(action: () -> T): T {
    acquire()
    try {
        return action()
    } finally {
        release()
    }
}

inline fun <T, R> Iterable<T>.flatMap(transform: (T) -> Iterable<R>): List<R> {
    val d = ArrayList<R>()
    for (item in this) d.addAll(transform(item))
    return d
}

inline fun <T, R, C : MutableCollection<in R>> Iterable<T>.mapTo(
    destination: C,
    transform: (T) -> R,
): C {
    for (item in this) destination.add(transform(item))
    return destination
}

inline fun <T, C : Iterable<T>> C.onEach(action: (T) -> Unit): C {
    for (item in this) action(item)
    return this
}

inline fun <C, R> C.ifBlank(defaultValue: () -> R): R where C : R =
    if ((this as CharSequence).isBlank()) defaultValue() else this

/** One template for the overloads of collections, maps, arrays and strings. */
inline fun <C, R> C.ifEmpty(defaultValue: () -> R): R where C : R {
    val empty =
        when (this) {
            is Collection<*> -> isEmpty()
            is Map<*, *> -> isEmpty()
            is Array<*> -> size == 0
            else -> (this as CharSequence).length == 0
        }
    return if (empty) defaultValue() else this
}

inline fun <E> buildList(builderAction: MutableList<E>.() -> Unit): List<E> {
    val d = ArrayList<E>()
    d.builderAction()
    return d
}

inline fun <E> buildList(capacity: Int, builderAction: MutableList<E>.() -> Unit): List<E> {
    val d = ArrayList<E>(capacity)
    d.builderAction()
    return d
}

inline fun <E> buildSet(builderAction: MutableSet<E>.() -> Unit): Set<E> {
    val d = LinkedHashSet<E>()
    d.builderAction()
    return d
}

inline fun <K, V> buildMap(builderAction: MutableMap<K, V>.() -> Unit): Map<K, V> {
    val d = LinkedHashMap<K, V>()
    d.builderAction()
    return d
}

inline fun <T, R : Any> Iterable<T>.firstNotNullOfOrNull(transform: (T) -> R?): R? {
    for (element in this) {
        val r = transform(element)
        if (r != null) return r
    }
    return null
}

inline fun <T, R : Any> Iterable<T>.firstNotNullOf(transform: (T) -> R?): R {
    for (element in this) {
        val r = transform(element)
        if (r != null) return r
    }
    throw NoSuchElementException(
        "No element of the collection was transformed to a non-null value."
    )
}

inline fun <T> List<T>.lastOrNull(predicate: (T) -> Boolean): T? {
    var i = size - 1
    while (i >= 0) {
        val e = this[i]
        if (predicate(e)) return e
        i--
    }
    return null
}

inline fun <T> List<T>.findLast(predicate: (T) -> Boolean): T? {
    var i = size - 1
    while (i >= 0) {
        val e = this[i]
        if (predicate(e)) return e
        i--
    }
    return null
}

inline fun <T> List<T>.indexOfLast(predicate: (T) -> Boolean): Int {
    var i = size - 1
    while (i >= 0) {
        if (predicate(this[i])) return i
        i--
    }
    return -1
}

inline fun <T> Iterable<T>.single(predicate: (T) -> Boolean): T {
    var single: T? = null
    var found = false
    for (element in this) {
        if (predicate(element)) {
            if (found)
                throw IllegalArgumentException(
                    "Collection contains more than one matching element."
                )
            single = element
            found = true
        }
    }
    if (!found)
        throw NoSuchElementException("Collection contains no element matching the predicate.")
    return single as T
}

inline fun <T> Iterable<T>.singleOrNull(predicate: (T) -> Boolean): T? {
    var single: T? = null
    var found = false
    for (element in this) {
        if (predicate(element)) {
            if (found) return null
            single = element
            found = true
        }
    }
    return single
}

inline fun <T> Iterable<T>.filterIndexed(predicate: (Int, T) -> Boolean): List<T> {
    val d = ArrayList<T>()
    var index = 0
    for (element in this) if (predicate(index++, element)) d.add(element)
    return d
}

inline fun <T, C : MutableCollection<in T>> Iterable<T>.filterTo(
    destination: C,
    predicate: (T) -> Boolean,
): C {
    for (element in this) if (predicate(element)) destination.add(element)
    return destination
}

inline fun <T, R : Any> Iterable<T>.mapIndexedNotNull(transform: (Int, T) -> R?): List<R> {
    val d = ArrayList<R>()
    var index = 0
    for (item in this) {
        val r = transform(index++, item)
        if (r != null) d.add(r)
    }
    return d
}

inline fun <T, R : Any, C : MutableCollection<in R>> Iterable<T>.mapNotNullTo(
    destination: C,
    transform: (T) -> R?,
): C {
    for (item in this) {
        val r = transform(item)
        if (r != null) destination.add(r)
    }
    return destination
}

inline fun <T> Iterable<T>.takeWhile(predicate: (T) -> Boolean): List<T> {
    val d = ArrayList<T>()
    for (item in this) {
        if (!predicate(item)) break
        d.add(item)
    }
    return d
}

inline fun <T> Iterable<T>.dropWhile(predicate: (T) -> Boolean): List<T> {
    var dropping = true
    val d = ArrayList<T>()
    for (item in this) {
        if (dropping && predicate(item)) continue
        dropping = false
        d.add(item)
    }
    return d
}

inline fun <T, K> Iterable<T>.distinctBy(selector: (T) -> K): List<T> {
    val seen = HashSet<K>()
    val d = ArrayList<T>()
    for (e in this) if (seen.add(selector(e))) d.add(e)
    return d
}

inline fun <T, R> Iterable<T>.foldIndexed(initial: R, operation: (Int, R, T) -> R): R {
    var index = 0
    var acc = initial
    for (element in this) acc = operation(index++, acc, element)
    return acc
}

inline fun <T, K, V> Iterable<T>.associateBy(
    keySelector: (T) -> K,
    valueTransform: (T) -> V,
): Map<K, V> {
    val d = LinkedHashMap<K, V>()
    for (element in this) d.put(keySelector(element), valueTransform(element))
    return d
}

inline fun <T, K, V> Iterable<T>.groupBy(
    keySelector: (T) -> K,
    valueTransform: (T) -> V,
): Map<K, List<V>> {
    val d = LinkedHashMap<K, ArrayList<V>>()
    for (element in this) {
        val k = keySelector(element)
        var l = d.get(k)
        if (l == null) {
            l = ArrayList<V>()
            d.put(k, l)
        }
        l.add(valueTransform(element))
    }
    return d
}

inline fun <T> Iterable<T>.sumOf(selector: (T) -> Int): Int {
    var sum = 0
    for (element in this) sum += selector(element)
    return sum
}

@JvmName("sumOfLong")
inline fun <T> Iterable<T>.sumOf(selector: (T) -> Long): Long {
    var sum = 0L
    for (element in this) sum += selector(element)
    return sum
}

@JvmName("sumOfDouble")
inline fun <T> Iterable<T>.sumOf(selector: (T) -> Double): Double {
    var sum = 0.0
    for (element in this) sum += selector(element)
    return sum
}

inline fun <T, C : Iterable<T>> C.onEachIndexed(action: (Int, T) -> Unit): C {
    var index = 0
    for (item in this) action(index++, item)
    return this
}

inline fun <T> List<T>.getOrElse(index: Int, defaultValue: (Int) -> T): T =
    if (index >= 0 && index < size) this[index] else defaultValue(index)

inline fun <T, R, V> Iterable<T>.zip(other: Iterable<R>, transform: (T, R) -> V): List<V> {
    val first = iterator()
    val second = other.iterator()
    val d = ArrayList<V>()
    while (first.hasNext() && second.hasNext()) d.add(transform(first.next(), second.next()))
    return d
}

inline fun <K, V, R> Map<out K, V>.map(transform: (Map.Entry<K, V>) -> R): List<R> {
    val d = ArrayList<R>(size)
    for (item in this.entries) d.add(transform(item))
    return d
}

inline fun <K, V, R : Any> Map<out K, V>.mapNotNull(transform: (Map.Entry<K, V>) -> R?): List<R> {
    val d = ArrayList<R>()
    for (item in this.entries) {
        val r = transform(item)
        if (r != null) d.add(r)
    }
    return d
}

inline fun <K, V, R> Map<out K, V>.mapValues(transform: (Map.Entry<K, V>) -> R): Map<K, R> {
    val d = LinkedHashMap<K, R>()
    for (item in this.entries) d.put(item.key, transform(item))
    return d
}

inline fun <K, V, R> Map<out K, V>.mapKeys(transform: (Map.Entry<K, V>) -> R): Map<R, V> {
    val d = LinkedHashMap<R, V>()
    for (item in this.entries) d.put(transform(item), item.value)
    return d
}

inline fun <K, V> Map<out K, V>.filter(predicate: (Map.Entry<K, V>) -> Boolean): Map<K, V> {
    val d = LinkedHashMap<K, V>()
    for (item in this.entries) if (predicate(item)) d.put(item.key, item.value)
    return d
}

inline fun <K, V> Map<out K, V>.filterValues(predicate: (V) -> Boolean): Map<K, V> {
    val d = LinkedHashMap<K, V>()
    for (item in this.entries) if (predicate(item.value)) d.put(item.key, item.value)
    return d
}

inline fun <K, V> Map<out K, V>.filterKeys(predicate: (K) -> Boolean): Map<K, V> {
    val d = LinkedHashMap<K, V>()
    for (item in this.entries) if (predicate(item.key)) d.put(item.key, item.value)
    return d
}

inline fun <K, V> Map<out K, V>.any(predicate: (Map.Entry<K, V>) -> Boolean): Boolean {
    for (item in this.entries) if (predicate(item)) return true
    return false
}

inline fun <K, V> Map<out K, V>.all(predicate: (Map.Entry<K, V>) -> Boolean): Boolean {
    for (item in this.entries) if (!predicate(item)) return false
    return true
}

inline fun <K, V> Map<out K, V>.none(predicate: (Map.Entry<K, V>) -> Boolean): Boolean {
    for (item in this.entries) if (predicate(item)) return false
    return true
}

inline fun <K, V> Map<K, V>.getOrElse(key: K, defaultValue: () -> V): V = get(key) ?: defaultValue()

inline fun <T> Sequence<T>.forEach(action: (T) -> Unit) {
    for (element in this) action(element)
}

inline fun <T> Sequence<T>.any(predicate: (T) -> Boolean): Boolean {
    for (element in this) if (predicate(element)) return true
    return false
}

inline fun <T> Sequence<T>.firstOrNull(predicate: (T) -> Boolean): T? {
    for (element in this) if (predicate(element)) return element
    return null
}

inline fun <T> Array<out T>.any(predicate: (T) -> Boolean): Boolean {
    for (element in this) if (predicate(element)) return true
    return false
}

inline fun <T> Array<out T>.all(predicate: (T) -> Boolean): Boolean {
    for (element in this) if (!predicate(element)) return false
    return true
}

inline fun <T> Array<out T>.firstOrNull(predicate: (T) -> Boolean): T? {
    for (element in this) if (predicate(element)) return element
    return null
}

inline fun <T> Array<out T>.filter(predicate: (T) -> Boolean): List<T> {
    val d = ArrayList<T>()
    for (element in this) if (predicate(element)) d.add(element)
    return d
}
