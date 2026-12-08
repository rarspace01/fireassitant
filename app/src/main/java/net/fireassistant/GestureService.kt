package net.fireassistant

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * Swipes up on the lock screen, reads the ADB pairing dialog in Settings (see [readPairing]), reports which Home Assistant dashboard is showing, and taps "Install" in the system package installer while an
 * update started by /api/update or the app's update button is pending (see [armInstall]). It also closes the
 * "Tapo Care Cloud Storage" ad in the Tapo live view shortly after /api/tapo/camera (see [armTapoAdDismiss]). Fire OS blocks keyguard dismissal for third-party
 * apps, so a swipe is the only way past the "Special Offers" (ad-supported) lock screen.
 */
class GestureService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // A tap inside Home Assistant may have navigated away from the dashboard we opened.
        if (event?.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED &&
            event.packageName?.toString() in Actions.HA_PACKAGES
        ) {
            openedDashboard = null
        }
        val now = System.currentTimeMillis()
        if (now < tapoAdArmedUntil && event?.packageName?.toString() == TAPO_PACKAGE) {
            dismissTapoAd(now)
            return
        }
        val awaitingDone = now < Prefs.installDoneUntil(this)
        if (now > installArmedUntil && !awaitingDone) return
        val root = rootInActiveWindow ?: return
        if (root.packageName?.toString() !in INSTALLER_PACKAGES) return
        if (awaitingDone) {
            // Final "App installed" dialog (DONE / OPEN). Tap DONE; the app restarts itself on MY_PACKAGE_REPLACED.
            val done = DONE_BUTTON_IDS.firstNotNullOfOrNull { id ->
                root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isClickable }
            } ?: DONE_BUTTON_TEXTS.firstNotNullOfOrNull { t ->
                root.findAccessibilityNodeInfosByText(t).firstOrNull { it.isClickable && it.isEnabled }
            }
            if (done != null && done.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                Prefs.setInstallDoneUntil(this, 0)
            }
            return
        }
        if (now > installArmedUntil) return
        val button = INSTALL_BUTTON_IDS.firstNotNullOfOrNull { id ->
            root.findAccessibilityNodeInfosByViewId(id).firstOrNull { it.isClickable }
        } ?: root.findAccessibilityNodeInfosByText("Install").firstOrNull { it.isClickable && it.isEnabled }
        if (button != null && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            installArmedUntil = 0
            // The update replaces this process, so remember in prefs that the "App installed" dialog still needs DONE.
            Prefs.setInstallDoneUntil(this, System.currentTimeMillis() + 3 * 60_000)
        }
    }

    override fun onInterrupt() = Unit

    private var lastTapoAdCheck = 0L

    /**
     * Closes the "Tapo Care Cloud Storage" upgrade banner with its X. The banner is found by its
     * title (text containing "Tapo Care" that isn't the plain "Tapo Care" button of the live view);
     * the X is a small, text-less node in the top-right corner of the banner. Only the X itself is
     * tapped, never the banner, because tapping the banner opens the upgrade page.
     */
    private fun dismissTapoAd(now: Long) {
        if (now - lastTapoAdCheck < 400) return
        lastTapoAdCheck = now
        val root = try { rootInActiveWindow } catch (e: Exception) { null } ?: return
        if (root.packageName?.toString() != TAPO_PACKAGE) return
        val titles = TAPO_AD_TITLES.flatMap { root.findAccessibilityNodeInfosByText(it) }
            .filter { n -> val t = n.text?.toString()?.trim().orEmpty(); t.length > "Tapo Care".length }
        tapoAdStatus = if (titles.isEmpty()) "armed, banner not seen yet" else "banner seen, close button not found"
        val screenH = resources.displayMetrics.heightPixels
        for (title in titles) {
            var container: AccessibilityNodeInfo? = title.parent
            var depth = 0
            while (container != null && depth++ < 5) {
                val c = container
                val b = Rect().also { c.getBoundsInScreen(it) }
                if (b.height() > screenH * 0.35f) break
                val close = findCloseButton(c, b)
                if (close != null && tapNode(close)) {
                    tapoAdArmedUntil = 0
                    tapoAdStatus = "closed at ${java.util.Date(now)}"
                    Log.i(TAG, "closed Tapo Care ad")
                    return
                }
                container = c.parent
            }
        }
    }

    private fun findCloseButton(container: AccessibilityNodeInfo, box: Rect): AccessibilityNodeInfo? {
        if (box.width() <= 0 || box.height() <= 0) return null
        val candidates = ArrayList<Pair<AccessibilityNodeInfo, Rect>>()
        val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(container) }
        var visited = 0
        while (queue.isNotEmpty() && visited++ < MAX_NODES) {
            val node = queue.removeFirst()
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            if (node === container) continue
            val desc = node.contentDescription?.toString().orEmpty()
            if (CLOSE_DESCRIPTIONS.any { desc.contains(it, ignoreCase = true) }) return node
            if (!node.text.isNullOrBlank()) continue
            val r = Rect().also { node.getBoundsInScreen(it) }
            val small = r.width() in 1..(box.width() / 5) && r.height() in 1..(box.width() / 5)
            val topRight = r.centerX() > box.left + box.width() * 0.75f && r.centerY() < box.top + box.height() * 0.4f
            if (small && topRight) candidates += node to r
        }
        // Most top-right first.
        return candidates.maxByOrNull { (_, r) -> r.centerX() - r.centerY() }?.first
    }

    /** Clicks [node] (or a small clickable parent of it); otherwise taps its centre. */
    private fun tapNode(node: AccessibilityNodeInfo): Boolean {
        val r = Rect().also { node.getBoundsInScreen(it) }
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth++ < 3) {
            val c = cur
            val cb = Rect().also { c.getBoundsInScreen(it) }
            // A clickable parent much bigger than the X is the banner itself: don't click that.
            if (cb.width() > r.width() * 3 || cb.height() > r.height() * 3) break
            if (c.isClickable && c.isEnabled) return c.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            cur = c.parent
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val path = Path().apply { moveTo(r.exactCenterX(), r.exactCenterY()) }
        val tap = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 50))
            .build()
        return dispatchGesture(tap, null, null)
    }

    private fun swipeUp(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val m = resources.displayMetrics
        val x = m.widthPixels / 2f
        val path = Path().apply {
            // Start at the very bottom edge, below any lock-screen ad button: a swipe that starts
            // on an ad can register as a tap and open an Appstore page.
            moveTo(x, m.heightPixels * 0.97f)
            lineTo(x, m.heightPixels * 0.30f)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 350))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    companion object {
        @Volatile
        var instance: GestureService? = null
            private set

        val isRunning get() = instance != null

        private val INSTALLER_PACKAGES = setOf("com.android.packageinstaller", "com.google.android.packageinstaller")
        private val INSTALL_BUTTON_IDS = listOf(
            "com.android.packageinstaller:id/ok_button",
            "com.google.android.packageinstaller:id/ok_button",
            "android:id/button1",
        )

        private val DONE_BUTTON_IDS = listOf(
            "com.android.packageinstaller:id/done_button",
            "com.google.android.packageinstaller:id/done_button",
        )
        private val DONE_BUTTON_TEXTS = listOf("Done", "Fertig")

        @Volatile
        private var installArmedUntil = 0L

        /** Allow the next installer confirmation dialog (within 3 minutes) to be tapped automatically. */
        fun armInstall() {
            installArmedUntil = System.currentTimeMillis() + 3 * 60_000
        }

        private const val TAG = "FireAssistant"
        private const val TAPO_PACKAGE = "com.tplink.iot"
        private val TAPO_AD_TITLES = listOf("Tapo Care")
        private val CLOSE_DESCRIPTIONS = listOf("close", "schließen", "dismiss")

        @Volatile
        private var tapoAdArmedUntil = 0L

        /** Close the Tapo Care ad if it shows up in the Tapo app within the next 30 seconds. */
        fun armTapoAdDismiss() {
            tapoAdArmedUntil = System.currentTimeMillis() + 30_000
            tapoAdStatus = "armed, banner not seen yet"
        }

        /** What the Tapo ad dismissal last did, for /api/debug/ui. */
        @Volatile
        var tapoAdStatus = "not armed"
            private set

        /**
         * The accessibility tree of the window in front as JSON (class, text, description, view id,
         * bounds, flags, children), for /api/debug/ui. Null if the service is off or nothing is
         * focused. Only covers the apps listed in accessibility_config.xml.
         */
        fun dumpActiveWindow(maxNodes: Int = 1500): JSONObject? {
            val root = try { instance?.rootInActiveWindow } catch (e: Exception) { null } ?: return null
            var count = 0
            fun dump(node: AccessibilityNodeInfo, depth: Int): JSONObject {
                count++
                val r = Rect().also { node.getBoundsInScreen(it) }
                val o = JSONObject()
                    .put("class", node.className?.toString())
                    .put("bounds", "[${r.left},${r.top}][${r.right},${r.bottom}]")
                node.text?.let { o.put("text", it.toString()) }
                node.contentDescription?.let { o.put("desc", it.toString()) }
                node.viewIdResourceName?.let { o.put("id", it) }
                if (node.isClickable) o.put("clickable", true)
                if (!node.isEnabled) o.put("enabled", false)
                if (!node.isVisibleToUser) o.put("visible", false)
                val kids = JSONArray()
                for (i in 0 until node.childCount) {
                    if (count >= maxNodes || depth > 60) { o.put("truncated", true); break }
                    node.getChild(i)?.let { kids.put(dump(it, depth + 1)) }
                }
                if (kids.length() > 0) o.put("children", kids)
                return o
            }
            val tree = try { dump(root, 0) } catch (e: Exception) { JSONObject().put("error", e.toString()) }
            return JSONObject()
                .put("package", root.packageName?.toString())
                .put("node_count", count)
                .put("tapo_ad", tapoAdStatus)
                .put("root", tree)
        }

        fun swipeUnlock(): Boolean = instance?.swipeUp() ?: false

        fun pressBack(): Boolean = instance?.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK) ?: false

        /**
         * Dashboard path last opened through the API, cleared when someone taps inside Home
         * Assistant. Fallback for [currentDashboard] when the WebView doesn't expose its URL.
         */
        @Volatile
        var openedDashboard: String? = null

        /** Package of the app in front, or null if unknown (service off, nothing focused). */
        fun foregroundPackage(): String? = try {
            instance?.rootInActiveWindow?.packageName?.toString()
        } catch (e: Exception) {
            null
        }

        /**
         * Dashboard path (e.g. `lovelace/kitchen`) Home Assistant is showing, read from the URL
         * that Chromium's WebView puts in the "url" extra of the page's accessibility node.
         * Falls back to [openedDashboard]; null if unknown.
         */
        fun currentDashboard(): String? {
            val url = try {
                instance?.rootInActiveWindow?.let(::findPageUrl)
            } catch (e: Exception) {
                null
            }
            return if (url != null) Uri.parse(url).path.orEmpty().trim('/') else openedDashboard
        }

        /** Breadth-first so the page node is found before any link inside it (links carry "url" too). */
        private fun findPageUrl(root: AccessibilityNodeInfo): String? {
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var visited = 0
            while (queue.isNotEmpty() && visited++ < MAX_NODES) {
                val node = queue.removeFirst()
                val url = node.extras?.getCharSequence("url")?.toString()
                if (url != null && (url.startsWith("http://") || url.startsWith("https://"))) return url
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            return null
        }

        /** Pairing code and (when shown) IP:port read from the Wireless debugging pairing dialog. */
        class PairingInfo(val code: String, val port: Int?)

        /** The pairing dialog's code and port if it is the window in front, else null. */
        fun readPairing(): PairingInfo? = try {
            instance?.rootInActiveWindow?.takeIf { it.packageName?.toString() == SETTINGS_PACKAGE }?.let(::parsePairing)
        } catch (e: Exception) {
            null
        }

        /**
         * Taps the first enabled, clickable row of the Settings window in front whose text contains
         * one of [needles] (case-insensitive substring). False if Settings isn't in front or nothing matched.
         */
        fun clickSettingsText(vararg needles: String): Boolean = try {
            val root = instance?.rootInActiveWindow
            if (root == null || root.packageName?.toString() != SETTINGS_PACKAGE) {
                false
            } else {
                needles.any { needle ->
                    root.findAccessibilityNodeInfosByText(needle).any { node ->
                        var cur: AccessibilityNodeInfo? = node
                        var depth = 0
                        while (cur != null && depth++ < 6 && !(cur.isClickable && cur.isEnabled)) cur = cur.parent
                        cur != null && cur.isClickable && cur.isEnabled && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    }
                }
            }
        } catch (e: Exception) {
            false
        }

        private fun parsePairing(root: AccessibilityNodeInfo): PairingInfo? {
            val texts = ArrayList<String>()
            val queue = ArrayDeque<AccessibilityNodeInfo>().apply { add(root) }
            var visited = 0
            while (queue.isNotEmpty() && visited++ < MAX_NODES) {
                val node = queue.removeFirst()
                node.text?.toString()?.let(texts::add)
                for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
            }
            // The settings row that opens the dialog carries the same label, so also require the digits.
            if (texts.none { t -> PAIRING_LABELS.any { t.contains(it, ignoreCase = true) } }) return null
            val code = texts.firstOrNull { PAIRING_CODE.matches(it.trim()) }?.trim() ?: return null
            val port = texts.firstNotNullOfOrNull { ENDPOINT.find(it)?.groupValues?.get(1)?.toIntOrNull() }
            return PairingInfo(code, port)
        }

        private const val SETTINGS_PACKAGE = "com.android.settings"
        private val PAIRING_LABELS = listOf("pairing code", "Kopplungscode")
        private val PAIRING_CODE = Regex("\\d{6}")
        private val ENDPOINT = Regex("\\d{1,3}(?:\\.\\d{1,3}){3}:(\\d{2,5})")

        private const val MAX_NODES = 300
    }
}
