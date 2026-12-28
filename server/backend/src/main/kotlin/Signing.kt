package at.quickme.overdub.server

import at.quickme.overdub.SignedUpdate
import at.quickme.overdub.apk.ApkInfo
import at.quickme.overdub.apk.ApkSigning
import at.quickme.overdub.apk.MAIN_TRACK
import at.quickme.overdub.apk.apkFeed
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
 * What the owner of the server sends to let it sign the tracks of an app.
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
 */
class Signing(private val db: Database, settings: Settings) {
    private val secrets = settings.signingSecret?.let(::Secrets)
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

    suspend fun setUp(app: String, setup: SigningSetup): SigningAnswer {
        val secrets = secrets ?: throw Refused(OFF)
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
            if (run("UPDATE apps SET id = id WHERE id = ?", app) == 0)
                throw Refused("There is no app $app.", 404)
            val main = newestApk(app, apkFeed(setup.applicationId, MAIN_TRACK))
            if (main != null && main != setup.versionCode to apk.certificate)
                throw Refused(
                    "Main has the versionCode ${main.first} and the certificate ${main.second}. " +
                        "The tracks need the same, or nobody could go back to it."
                )
            // apps in use know this key, so it stays
            val before = stored(app, secrets)
            val id = before?.second?.setup?.applicationId ?: setup.applicationId
            if (id != setup.applicationId)
                throw Refused("The tracks of $app are for $id. Add another app for this one.")
            val (point, trackKey) = before?.let { it.first to it.second.trackKey } ?: newKey()
            run(
                """INSERT INTO signing (app, package, version_code, certificate, public_key, secret)
                VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (app) DO UPDATE SET package = excluded.package,
                version_code = excluded.version_code, certificate = excluded.certificate, secret = excluded.secret""",
                app,
                setup.applicationId,
                setup.versionCode,
                apk.certificate,
                point,
                secrets.seal(Json.encodeToString(Stored(setup, trackKey))),
            )
            SigningAnswer(point, apk.certificate)
        }
    }

    internal suspend fun signer(app: String): Signer {
        val secrets = secrets ?: throw Refused(OFF)
        val (point, stored) =
            db.use { stored(app, secrets) }
                ?: throw Refused("$app has no signing key yet. Run `overdub track setup`.")
        return Signer(
            stored.setup.applicationId,
            stored.setup.versionCode,
            point,
            stored.setup.open(),
            stored.trackKey,
        )
    }

    private fun Transaction.stored(app: String, secrets: Secrets): Pair<String, Stored>? =
        query("SELECT public_key, secret FROM signing WHERE app = ?", app) {
                it.getString(1) to it.getString(2)
            }
            .firstOrNull()
            ?.let { (point, sealed) ->
                val text =
                    secrets.open(sealed)
                        ?: throw Refused("OVERDUB_SIGNING_SECRET is not the one from the setup.")
                point to Json.decodeFromString<Stored>(text)
            }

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
        const val OFF = "This server signs nothing, because OVERDUB_SIGNING_SECRET is not set."
    }
}
