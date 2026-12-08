package net.fireassistant

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Setup screen: shows the API URL/token and walks through the three permissions. */
class MainActivity : Activity() {
    private lateinit var info: TextView
    private lateinit var adminStatus: TextView
    private lateinit var overlayStatus: TextView
    private lateinit var a11yStatus: TextView
    private lateinit var adsStatus: TextView
    private lateinit var updateStatus: TextView
    private lateinit var updateButton: Button
    private val ui = Handler(Looper.getMainLooper())
    private var pending: Release? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
        }
        info = text(root, 16f)

        adminStatus = text(root, 16f)
        button(root, "Enable device admin (screen off)") {
            startActivity(
                Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN)
                    .putExtra(DevicePolicyManager.EXTRA_DEVICE_ADMIN, Actions.adminComponent(this)),
            )
        }
        overlayStatus = text(root, 16f)
        button(root, "Allow display over other apps (open HA)") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
        a11yStatus = text(root, 16f)
        button(root, "Enable accessibility service (needed for unlock)") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        adsStatus = text(root, 16f)
        button(root, "Share token") {
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND)
                        .setType("text/plain")
                        .putExtra(Intent.EXTRA_SUBJECT, "Fire Assistant API token")
                        .putExtra(Intent.EXTRA_TEXT, Prefs.token(this)),
                    "Share token",
                ),
            )
        }
        button(root, "Regenerate token") {
            Prefs.regenerateToken(this)
            ApiService.stop(this)
            ApiService.start(this)
            refresh()
        }
        updateStatus = text(root, 16f)
        updateStatus.text = "\nVersion ${packageManager.getPackageInfo(packageName, 0).versionName}"
        updateButton = button(root, "Check for updates") { onUpdateClicked() }
        setContentView(ScrollView(this).apply { addView(root) })
    }

    override fun onResume() {
        super.onResume()
        ApiService.start(this)
        refresh()
    }

    private fun refresh() {
        @Suppress("DEPRECATION")
        val ip = Formatter.formatIpAddress(
            (applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo.ipAddress,
        )
        val base = "http://$ip:${Prefs.PORT}"
        val token = Prefs.token(this)
        info.text = "Fire Assistant API\n\n$base\nToken: $token\n\n" +
            "curl -H 'Authorization: Bearer $token' $base/api/wake\n\n" +
            "Endpoints: /api/wake, /api/sleep, /api/unlock, /api/ha, /api/ha/dashboard?path=lovelace/kitchen, /api/tapo/camera?id=<device id>, /api/debug/ui, /api/adb\n"

        val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        adminStatus.text = status("Device admin", dpm.isAdminActive(Actions.adminComponent(this)))
        overlayStatus.text = status(
            "Display over other apps",
            Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this),
        )
        a11yStatus.text = status("Accessibility service", GestureService.isRunning)
        adsStatus.text = if (LockscreenAds.canBlock(this)) {
            LockscreenAds.block(this)
            "\nLock screen ad blocking (optional): OK (${LockscreenAds.state(this)})"
        } else {
            "\nLock screen ad blocking (optional): NOT GRANTED\nTo enable, run from a PC:\n${LockscreenAds.GRANT_COMMAND}"
        }
    }

    private fun onUpdateClicked() {
        val release = pending
        updateButton.isEnabled = false
        if (release == null) {
            setUpdateStatus("Checking...")
            background {
                val latest = Updater.latest()
                ui.post {
                    updateButton.isEnabled = true
                    when {
                        latest == null -> setUpdateStatus("No release found")
                        latest.build > Updater.installedBuild(this) -> {
                            pending = latest
                            setUpdateStatus("${latest.tag} available")
                            updateButton.text = "Download and install ${latest.tag}"
                        }
                        else -> setUpdateStatus("Up to date (${latest.tag})")
                    }
                }
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                updateButton.isEnabled = true
                setUpdateStatus("Allow installing from this app, then tap again")
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
                return
            }
            setUpdateStatus("Downloading ${release.tag}...")
            background {
                val apk = Updater.download(this, release)
                ui.post {
                    updateButton.isEnabled = true
                    setUpdateStatus("${release.tag} downloaded")
                    // Let the accessibility service tap Install, same as /api/update; without it
                    // the installer simply waits for a manual tap.
                    GestureService.armInstall()
                    Updater.install(this, apk)
                }
            }
        }
    }

    /** Runs [block] on a worker thread; failures show up in the update status line. */
    private fun background(block: () -> Unit) {
        Thread {
            try {
                block()
            } catch (e: Exception) {
                ui.post {
                    updateButton.isEnabled = true
                    setUpdateStatus("Update failed: ${e.message}")
                }
            }
        }.start()
    }

    private fun setUpdateStatus(msg: String) {
        updateStatus.text = "\nVersion ${packageManager.getPackageInfo(packageName, 0).versionName}\n$msg"
    }

    private fun status(name: String, on: Boolean) = "\n$name: ${if (on) "OK" else "NOT GRANTED"}"

    private fun text(parent: LinearLayout, size: Float) =
        TextView(this).apply { textSize = size; parent.addView(this) }

    private fun button(parent: LinearLayout, label: String, onClick: () -> Unit) =
        Button(this).apply {
            text = label
            setOnClickListener { _: View -> onClick() }
            parent.addView(this)
        }
}
