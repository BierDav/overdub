@file:Suppress("PackageDirectoryMismatch")

package android.os

class Bundle {
    private val values = LinkedHashMap<String, Any?>()

    /** Android 12 and older read everything at once, also what they cannot. */
    var isBroken = false

    fun putString(key: String, value: String?) = values.set(key, value)

    fun getString(key: String, other: String?): String? = values[key] as? String ?: other

    fun putBundle(key: String, value: Bundle) = values.set(key, value)

    fun getBundle(key: String): Bundle? = values[key] as? Bundle

    fun remove(key: String) {
        values.remove(key)
    }

    fun keySet(): Set<String> = values.keys.also { check(!isBroken) }
}
