package at.quickme.overdub.server

import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.ApkInfo
import at.quickme.overdub.apk.ApkSigning
import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.apkFeed
import at.quickme.overdub.console.State
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the owner of an app sends to let the server sign its tracks.
 *
 * @property keystore the one that Android knows the app by, in Base64
 */
@Serializable
data class SigningSetup(
    val applicationId: String,
    val versionCode: Long,
    val keystore: String,
    val password: String,
    val alias: String,
    val keyPassword: String = password,
)

/** @property publicKey for `trackKey` in the app. The private one never leaves the server. */
@Serializable data class SigningAnswer(val publicKey: String, val certificate: String)

/**
 * Signs what is on the tracks of branches, see ADR 0019. It never has the key of Main, so whoever
 * takes over this server can bring code of their own only to people who choose a track.
 *
 * Its keys are encrypted with a random key for each app, and the database has that one only
 * encrypted with tokens. So the server can sign only while somebody sends one of these.
 */
class Signing(
    private val db: Database,
    settings: Settings,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val address = settings.address

    @Serializable private class Stored(val setup: SigningSetup, val trackKey: String)

    internal class Signer(
        val applicationId: String,
        val versionCode: Long,
        val publicKey: String,
        val apk: ApkSigning,
        private val trackKey: String,
    ) {
        fun signed(number: Long, payload: ByteArray): ByteArray =
            SignedUpdate(sign(SignedUpdate.signedPart(number, payload)), number, payload)
                .toByteArray()

        fun sign(data: ByteArray): ByteArray {
            val key = PKCS8EncodedKeySpec(Base64.getDecoder().decode(trackKey))
            return Signature.getInstance("SHA256withECDSA").run {
                initSign(KeyFactory.getInstance("EC").generatePrivate(key))
                update(data)
                sign()
            }
        }
    }

    /**
     * @param token of the app. From now on it opens the keys, and can make tokens that do.
     * @param replaces whether to make new keys if the token does not open those that are there
     */
    suspend fun setUp(
        app: String,
        token: String,
        setup: SigningSetup,
        replaces: Boolean = false,
    ): SigningAnswer {
        val apk =
            try {
                apkFeed(setup.applicationId, MAIN_TRACK)
                require(setup.versionCode > 0) { "The versionCode has to be positive" }
                setup.open()
            } catch (e: GeneralSecurityException) {
                throw Refused("The keystore does not open: ${e.message}", cause = e)
            } catch (e: IOException) {
                throw Refused("The keystore does not open: ${e.message}", cause = e)
            } catch (e: IllegalArgumentException) {
                throw Refused(e.message.orEmpty(), cause = e)
            }
        return db.use {
            // a second one waits here, or each would make a key
            lock(app)
            val main = newestApk(app, apkFeed(setup.applicationId, MAIN_TRACK))
            if (main != null && main != setup.versionCode to apk.certificate)
                throw Refused(
                    "Main has the versionCode ${main.first} and the certificate ${main.second}. " +
                        "The tracks need the same, or nobody could go back to it."
                )
            val row = row(app)
            if (row != null && row.applicationId != setup.applicationId)
                throw Refused(
                    "The tracks of $app are for ${row.applicationId}. Add another app for this one."
                )
            val opened = keyOf(app, token)
            if (row != null && opened == null && !replaces)
                throw Refused(
                    "$app has a key for tracks that this token does not open. Use the token of the first setup, or pass --replace. Then the tokens for tracks end, and the app needs a new trackKey."
                )
            val key = opened ?: Secrets.random()
            if (opened == null) {
                run("DELETE FROM tokens WHERE app = ? AND tracks_only = 1", app)
                run("UPDATE tokens SET signing_key = NULL WHERE app = ?", app)
                val isKept =
                    run(
                        "UPDATE tokens SET signing_key = ? WHERE app = ? AND hash = ?",
                        ofToken(token).seal(key),
                        app,
                        Auth.hash(token),
                    ) == 1
                if (!isKept) throw Refused("The token is not one of $app.", 401)
                if (row != null) endTracks(app)
            }
            // apps in use know this one, so it stays
            val (point, trackKey) =
                if (row != null && opened != null) row.publicKey to row.open(key).trackKey
                else newKey()
            run(
                """INSERT INTO signing (app, package, version_code, certificate, public_key, secret)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (app) DO UPDATE SET package = excluded.package,
                version_code = excluded.version_code, certificate = excluded.certificate, public_key = excluded.public_key,
                secret = excluded.secret""",
                app,
                setup.applicationId,
                setup.versionCode,
                apk.certificate,
                point,
                Secrets(key).seal(Json.encodeToString(Stored(setup, trackKey))),
            )
            SigningAnswer(point, apk.certificate)
        }
    }

    /**
     * @param token of the app, which opens the keys itself
     * @return one for a computer that builds branches. It can publish nothing to Main.
     */
    suspend fun token(app: String, token: String, name: String): String = db.use {
        // not with a key that a setup is replacing
        lock(app)
        val (_, key) = unlocked(app, token)
        addToken(app, name, now(), tracksOnly = true) { ofToken(it).seal(key) }
    }

    internal suspend fun signer(app: String, token: String): Signer {
        val (row, key) = db.use { unlocked(app, token) }
        val stored = row.open(key)
        return Signer(
            stored.setup.applicationId,
            stored.setup.versionCode,
            row.publicKey,
            stored.setup.open(),
            stored.trackKey,
        )
    }

    /** What the old keys have signed is of no use for an app with the new one. */
    private fun Transaction.endTracks(app: String) {
        val time = now()
        run("UPDATE tracks SET ended_at = ? WHERE app = ? AND ended_at IS NULL", time, app)
        run(
            """UPDATE rollouts SET state = ?, step_since = ? WHERE app = ? AND state = ?
            AND track IN (SELECT name FROM tracks WHERE app = ?)""",
            State.REPLACED.name,
            time,
            app,
            State.DONE.name,
            app,
        )
    }

    private class Row(val applicationId: String, val publicKey: String, val secret: String) {
        fun open(key: String): Stored =
            Json.decodeFromString(checkNotNull(Secrets(key).open(secret)) { "another key" })
    }

    private fun Transaction.lock(app: String) {
        if (run("UPDATE apps SET id = id WHERE id = ?", app) == 0)
            throw Refused("There is no app $app.", 404)
    }

    private fun Transaction.row(app: String): Row? =
        query("SELECT package, public_key, secret FROM signing WHERE app = ?", app) {
                Row(it.getString(1), it.getString(2), it.getString(3))
            }
            .firstOrNull()

    /** Null if the token was not made for signing. */
    private fun Transaction.keyOf(app: String, token: String): String? =
        query("SELECT signing_key FROM tokens WHERE app = ? AND hash = ?", app, Auth.hash(token)) {
                it.getString(1)
            }
            .firstOrNull()
            ?.let(ofToken(token)::open)

    private fun Transaction.unlocked(app: String, token: String): Pair<Row, String> {
        val row =
            row(app) ?: throw Refused("$app has no signing key yet. Run `overdub track setup`.")
        val key =
            keyOf(app, token)
                ?: throw Refused(
                    "This token cannot sign. Use the one of `overdub track setup`, or one that `overdub track token` has made.",
                    403,
                )
        return row to key
    }

    /** The database has the hash of the token as well, so that one must not be the key. */
    private fun ofToken(token: String) = Secrets("signing $token")

    private fun SigningSetup.open() =
        ApkSigning(Base64.getDecoder().decode(keystore), password, alias, keyPassword)

    private fun newKey(): Pair<String, String> {
        val pair =
            KeyPairGenerator.getInstance("EC")
                .apply { initialize(ECGenParameterSpec("secp256r1")) }
                .generateKeyPair()
        val encoder = Base64.getEncoder()
        val point = pair.public.encoded.takeLast(POINT).toByteArray()
        return encoder.encodeToString(point) to encoder.encodeToString(pair.private.encoded)
    }

    /**
     * An APK of the branch must stay one of this app that finds its way back. It could still do
     * that wrong on purpose: whoever has a token for tracks is trusted with the data of the app.
     */
    internal fun check(app: String, mainKey: String, signer: Signer, apk: ApkInfo) {
        fun must(what: String, isRight: Boolean) {
            if (!isRight) throw Refused("The APK is not signed: $what.")
        }
        must("it is ${apk.applicationId}", apk.applicationId == signer.applicationId)
        must(
            "its versionCode is ${apk.versionCode}, not ${signer.versionCode}. Nobody could go back to Main",
            apk.versionCode == signer.versionCode,
        )
        must("it is debuggable", !apk.isDebuggable)
        must("it has another publicKey", apk.setting(ApkInfo.KEY) == mainKey)
        must("it has another trackKey", apk.setting(ApkInfo.TRACK_KEY) == signer.publicKey)
        must(
            "it asks another server",
            apk.setting(ApkInfo.SERVER).trimEnd('/') == "$address/$app",
        )
        // Shizuku would give the rights of the shell to every branch
        must("it uses Shizuku", apk.setting(ApkInfo.MODE) != "SHIZUKU")
    }

    private companion object {
        const val POINT = 65
    }
}
