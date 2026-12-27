package at.quickme.overdub.installer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import at.quickme.overdub.android.Client
import at.quickme.overdub.android.certificate
import at.quickme.overdub.android.signingFlags
import rikka.shizuku.Shizuku

internal fun Context.approvals() = getSharedPreferences("clients", Context.MODE_PRIVATE)

internal fun allowed() =
    Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED

/** Only this activity changes the allowlist. No target, key or channel comes from its caller. */
class AccessActivity : Activity() {
    private val connected = Shizuku.OnBinderReceivedListener { show() }
    private val disconnected = Shizuku.OnBinderDeadListener { show() }
    private val result = Shizuku.OnRequestPermissionResultListener { _, _ -> show() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Shizuku.addBinderReceivedListener(connected)
        Shizuku.addBinderDeadListener(disconnected)
        Shizuku.addRequestPermissionResultListener(result)
    }

    override fun onResume() {
        super.onResume()
        show()
    }

    private fun show() {
        val content =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                val space = (24 * resources.displayMetrics.density).toInt()
                setPadding(space, 2 * space, space, space)
            }
        fun label(value: String, heading: Boolean = false) =
            content.addView(
                TextView(this).apply {
                    text = value
                    textSize = if (heading) 26f else 16f
                    if (heading) setTypeface(null, Typeface.BOLD)
                    setPadding(0, 20, 0, 20)
                    setTextIsSelectable(true)
                }
            )
        label("Overdub Installer", true)
        label(
            "Allow selected development apps to update themselves without another confirmation. An update closes the app."
        )
        when {
            !Shizuku.pingBinder() -> label("Start Shizuku to enable automatic installation.")
            !allowed() ->
                content.addView(
                    Button(this).apply {
                        text = "Authorize with Shizuku"
                        filterTouchesWhenObscured = true
                        setOnClickListener { Shizuku.requestPermission(1) }
                    }
                )
            else -> label("Shizuku is connected.")
        }
        val signer = packageManager.getPackageInfo(packageName, signingFlags).certificate
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val eligible =
            packageManager
                .queryIntentActivities(launcher, 0)
                .map { it.activityInfo.packageName }
                .distinct()
                .sorted()
                .mapNotNull { name ->
                    runCatching { Client(packageManager, name) }
                        .getOrNull()
                        ?.takeIf {
                            it.mode == "SHIZUKU" && it.companionSigner == signer
                        }
                }
        if (eligible.isEmpty()) label("No compatible development apps installed.")
        val prefs = approvals()
        for (client in eligible) {
            content.addView(
                CheckBox(this).apply {
                    filterTouchesWhenObscured = true
                    text = "${client.id} · ${client.channel}"
                    isChecked = prefs.getString(client.id, null) == client.approval
                    setOnCheckedChangeListener { _, enabled ->
                        prefs
                            .edit()
                            .putString(client.id, if (enabled) client.approval else null)
                            .apply()
                    }
                }
            )
            label("Publisher key\n${client.key}")
        }
        label("Installer certificate (SHA-256)\n$signer")
        setContentView(ScrollView(this).apply { addView(content) })
    }

    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(connected)
        Shizuku.removeBinderDeadListener(disconnected)
        Shizuku.removeRequestPermissionResultListener(result)
        super.onDestroy()
    }
}
