@file:Suppress("PackageDirectoryMismatch")

package android.os

class Bundle {
    private val values = LinkedHashMap<String, Any?>()

    /** Android 12 and older read everything at once, also what they cannot. */
    var isBroken = false
    var firstReadFails = false

    private fun read() {
        if (firstReadFails) {
            firstReadFails = false
            error("unreadable entry")
        }
    }

    fun putString(key: String, value: String?) = values.set(key, value)

    fun getString(key: String, other: String?): String? =
        values.also { read() }[key] as? String ?: other

    fun putBundle(key: String, value: Bundle) = values.set(key, value)

    fun get(key: String): Any? = values[key]

    fun getBundle(key: String): Bundle? = values[key] as? Bundle

    fun remove(key: String) {
        values.remove(key)
    }

    fun keySet(): Set<String> =
        values.keys.also {
            read()
            check(!isBroken)
        }
}
