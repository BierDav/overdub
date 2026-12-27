package at.quickme.overdub.gradle

import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import java.net.URI
import java.util.Base64
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.provider.Property

/** On the Android application module. Only the debug build type receives these inputs. */
interface ApkExtension {
    val channel: Property<String>
    val publicKey: Property<String>
    val server: Property<String>
    val automatic: Property<Boolean>
    val shizuku: Property<Boolean>
    val installerCertificate: Property<String>
}

class ApkPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        val options = target.extensions.create("overdubApk", ApkExtension::class.java)
        options.channel.convention("development")
        options.automatic.convention(false)
        options.shizuku.convention(false)
        options.installerCertificate.convention("")
        target.pluginManager.withPlugin("com.android.application") {
            target.dependencies.add(
                "debugImplementation",
                "at.quickme.overdub:overdub-dev-android:${OverdubPlugin.VERSION}",
            )
            val components =
                target.extensions.getByType(ApplicationAndroidComponentsExtension::class.java)
            components.finalizeDsl { android ->
                val debug = android.buildTypes.getByName("debug")
                require(debug.isDebuggable) { "APK updates require a debuggable build" }
                debug.manifestPlaceholders.putAll(options.placeholders())
            }
        }
    }

    private fun ApkExtension.placeholders(): Map<String, String> {
        val url = URI(server.get())
        require(
            server.get().matches(Regex("overdub://dev/[a-f0-9]{64}")) ||
                (url.scheme == "https" &&
                    url.host != null &&
                    url.fragment == null &&
                    url.userInfo == null &&
                    url.query == null)
        ) {
            "Use HTTPS or a trusted overdub://dev/ link for APK updates"
        }
        val point = Base64.getDecoder().decode(publicKey.get())
        require(point.size == 65 && point.first() == 4.toByte()) {
            "Use the public key from overdub keygen"
        }
        require(channel.get().matches(Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,62}"))) {
            "Invalid APK channel"
        }
        val signer = installerCertificate.get().replace(":", "").lowercase()
        val mode =
            when {
                shizuku.get() -> {
                    require(Regex("[a-f0-9]{64}").matches(signer)) {
                        "Pin the installerCertificate for Shizuku"
                    }
                    "SHIZUKU"
                }
                automatic.get() -> "AUTOMATIC"
                else -> "ASK"
            }
        return mapOf(
            "overdubApkChannel" to channel.get(),
            "overdubApkServer" to server.get(),
            "overdubApkKey" to publicKey.get(),
            "overdubApkMode" to mode,
            "overdubApkInstaller" to signer,
        )
    }
}
