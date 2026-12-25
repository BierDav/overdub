package at.quickme.overdub.dev

/** Both sides have to speak the same version of the protocol. */
internal const val PROTOCOL = "overdub/dev/1"

/** An address, for example, is none: older versions wanted one. */
internal fun isKey(server: String) = server.length == 64 && server.all { it in "0123456789abcdef" }

/** `overdub dev` calculates the same one, see `DevKey` there. So nobody has to tell the app. */
internal fun portOf(key: String) = 20_000 + key.take(8).toLong(16).mod(10_000)
