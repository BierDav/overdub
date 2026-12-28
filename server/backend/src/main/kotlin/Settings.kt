package at.quickme.overdub.server

import java.net.URI
import java.net.URLEncoder
import okhttp3.HttpUrl.Companion.toHttpUrl

/** All settings come from the environment. The names for the sign-in are those of Schmäh. */
class Settings(private val environment: Map<String, String> = System.getenv()) {
    private fun get(name: String) = environment[name]?.trim()?.takeIf { it.isNotEmpty() }

    val host = get("HOST") ?: "127.0.0.1"
    val port = get("PORT")?.toInt() ?: 3000

    /** Where people and apps find this server, without a slash at the end. */
    val address = (get("OVERDUB_URL") ?: "http://localhost:$port").trimEnd('/')
    val database = jdbc(get("DATABASE_URL") ?: "jdbc:sqlite:overdub.db")

    /** Signs in without a provider, and may do everything. */
    val adminToken = get("OVERDUB_ADMIN_TOKEN")
    val provider: Provider? = run {
        val isQuickme = get("OAUTH_PROVIDER") == "quickme"
        val issuer = get("OAUTH_ISSUER") ?: if (isQuickme) "https://auth.quickme.at/oidc" else null
        val client = get("OAUTH_CLIENT_ID")
        if (issuer == null || client == null) null
        else
            Provider(
                name = get("OAUTH_PROVIDER_NAME") ?: if (isQuickme) "Quickme" else "single sign-on",
                issuer = issuer.trimEnd('/'),
                client = client,
                secret = get("OAUTH_CLIENT_SECRET"),
                scopes = get("OAUTH_SCOPES") ?: "openid profile email identities offline_access",
                redirect = get("OAUTH_REDIRECT_URI") ?: "$address/api/auth/callback",
            )
    }

    /** Addresses for messages that may be in the network of this server, and without https. */
    val internalHooks: Set<String> =
        get("OVERDUB_INTERNAL_HOOKS")
            .orEmpty()
            .split(',')
            .filter { it.isNotBlank() }
            .map { it.trim().toHttpUrl().origin }
            .toSet()
    val gitea = (get("GITEA_URL") ?: "https://gitea.quickme.at").trimEnd('/')

    /**
     * Protects sessions. It has to stay the same over restarts, or everybody has to sign in again.
     */
    val sessionSecret =
        get("OAUTH_SESSION_SECRET")
            ?: adminToken
            ?: provider?.secret
            ?: error("Set OVERDUB_ADMIN_TOKEN, or OAUTH_CLIENT_ID and OAUTH_SESSION_SECRET.")

    /**
     * Encrypts the keys that this server signs tracks with. Without it, the server signs nothing.
     */
    val signingSecret = get("OVERDUB_SIGNING_SECRET")

    class Provider(
        val name: String,
        val issuer: String,
        val client: String,
        val secret: String?,
        val scopes: String,
        val redirect: String,
    )

    companion object {
        /** Platforms hand out `postgres://user:password@host/name`, but Java wants another form. */
        fun jdbc(url: String): String {
            if (url.startsWith("jdbc:")) return url
            val uri = URI(url)
            val login = uri.rawUserInfo.orEmpty().split(':', limit = 2)
            val port = if (uri.port > 0) ":${uri.port}" else ""
            val query =
                listOfNotNull(
                    uri.rawQuery,
                    login[0].takeIf { it.isNotEmpty() }?.let { "user=$it" },
                    login.getOrNull(1)?.let { "password=$it" },
                )
            return "jdbc:postgresql://${uri.host}$port${uri.rawPath}?" + query.joinToString("&")
        }
    }
}

fun String.encoded(): String = URLEncoder.encode(this, Charsets.UTF_8)
