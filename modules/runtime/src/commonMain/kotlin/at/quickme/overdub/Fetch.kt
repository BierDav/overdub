package at.quickme.overdub

/**
 * The body of the answer of a web server, null if there is none or it is not a success. Public for
 * hot reload only.
 */
expect fun overdubFetch(url: String): ByteArray?
