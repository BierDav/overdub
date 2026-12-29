package at.quickme.overdub.apk

import com.android.apksig.ApkVerifier
import com.android.apksig.apk.ApkFormatException
import com.android.apksig.apk.ApkUtils
import com.android.apksig.internal.apk.AndroidBinXmlParser
import com.android.apksig.util.DataSources
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * What a standalone APK says about itself.
 *
 * @property settings the values of `overdubApk`, by their name in the manifest without the prefix
 */
class ApkInfo
private constructor(
    val applicationId: String,
    val versionCode: Long,
    val versionName: String,
    val minSdk: Int,
    val isDebuggable: Boolean,
    val abis: Set<String>,
    val settings: Map<String, String>,
) {
    /** Release builds with tracks share one versionCode, so that Android allows every switch. */
    val isSwitchable: Boolean
        get() = !isDebuggable && setting(TRACK_KEY).isNotEmpty()

    fun setting(name: String): String = settings[name].orEmpty()

    /** What this build knows, see `overdubApk.migrations` and `overdubApk.dataVersions`. */
    val migrations: Set<String>
        get() = setting(MIGRATIONS).split(',').filter { it.isNotEmpty() }.toSortedSet()

    /** Where a build goes if nobody says it. */
    val channel: String
        get() = if (isSwitchable) MAIN_TRACK else "development"

    /** Apps from before tracks refuse fields that they do not know, so only others get these. */
    fun release(
        file: File,
        certificate: String,
        channel: String,
        publishedAt: Long,
        notes: String = "",
        buildId: String = "",
        commit: String = "",
    ) =
        ApkRelease(
            applicationId,
            channel,
            versionCode,
            versionName,
            minSdk,
            file.length(),
            ApkRelease.digest(file),
            certificate,
            publishedAt,
            notes,
            buildId,
            abis,
            isSwitchable,
            if (isSwitchable) migrations else emptySet(),
            if (isSwitchable) commit else "",
        )

    companion object {
        const val PREFIX = "at.quickme.overdub.apk."
        const val KEY = "key"
        const val TRACK_KEY = "trackKey"
        const val SERVER = "server"
        const val MODE = "mode"
        const val MIGRATIONS = "migrations"

        /** The SHA-256 of its only signer. Fails if the signature is not valid. */
        fun certificate(file: File): String = readable {
            val result = ApkVerifier.Builder(file).build().verify()
            require(result.isVerified) { "Invalid APK signature: ${result.errors}" }
            val signer =
                result.signerCertificates.singleOrNull() ?: error("Expected one APK signer")
            MessageDigest.getInstance("SHA-256").digest(signer.encoded).toHexString()
        }

        fun of(file: File): ApkInfo = readable {
            val manifest =
                RandomAccessFile(file, "r").use {
                    ApkUtils.getAndroidManifest(DataSources.asDataSource(it))
                }
            val code = ApkUtils.getLongVersionCodeFromBinaryAndroidManifest(manifest.duplicate())
            val abis =
                ZipFile(file).use { zip ->
                    zip.entries()
                        .asSequence()
                        .map { it.name }
                        .filter { it.startsWith("lib/") && it.endsWith(".so") }
                        .map { it.split('/')[1] }
                        .toSortedSet()
                }
            val (name, settings) = texts(manifest.duplicate())
            ApkInfo(
                ApkUtils.getPackageNameFromBinaryAndroidManifest(manifest.duplicate()),
                code,
                name ?: code.toString(),
                ApkUtils.getMinSdkVersionFromBinaryAndroidManifest(manifest.duplicate()),
                ApkUtils.getDebuggableFromBinaryAndroidManifest(manifest.duplicate()),
                abis,
                settings,
            )
        }

        private fun texts(manifest: ByteBuffer): Pair<String?, Map<String, String>> {
            val xml = AndroidBinXmlParser(manifest)
            var name: String? = null
            val settings = HashMap<String, String>()
            while (xml.next() != AndroidBinXmlParser.EVENT_END_DOCUMENT) {
                if (xml.eventType != AndroidBinXmlParser.EVENT_START_ELEMENT) continue
                require(xml.name != "uses-split") { "Requires split APKs" }
                val attributes = (0 until xml.attributeCount).associateBy(xml::getAttributeName)
                fun text(attribute: String): String? =
                    attributes[attribute]
                        ?.takeIf {
                            xml.getAttributeValueType(it) == AndroidBinXmlParser.VALUE_TYPE_STRING
                        }
                        ?.let(xml::getAttributeStringValue)
                require("split" !in attributes && "requiredSplitTypes" !in attributes) {
                    "Publish a standalone APK"
                }
                attributes["isSplitRequired"]?.let {
                    require(!xml.getAttributeBooleanValue(it)) { "Requires split APKs" }
                }
                text("versionName")?.let { name = it }
                val setting = text("name")?.takeIf { xml.name == "meta-data" }.orEmpty()
                if (setting.startsWith(PREFIX))
                    // the client reads the last one, and Android refuses two of the same name
                    settings[setting.removePrefix(PREFIX)] =
                        text("value").orEmpty().removePrefix("value:")
            }
            return name to settings
        }
    }
}

/** The library has exceptions of its own for a file that is no APK. */
internal fun <T> readable(action: () -> T): T =
    try {
        action()
    } catch (e: ApkFormatException) {
        throw IllegalArgumentException("That is no complete APK: ${e.message}", e)
    }
