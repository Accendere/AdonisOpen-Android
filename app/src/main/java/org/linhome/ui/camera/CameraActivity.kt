/*
 * Copyright (c) 2026 Adonis Open Contributors.
 *
 * This file is part of Adonis Open (fork of linhome-android).
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */

package org.linhome.ui.camera

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.graphics.Bitmap
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.linhome.BuildConfig
import org.linhome.GenericActivity
import org.linhome.LinhomeApplication
import org.linhome.compatibility.Compatibility
import org.linhome.customisation.Texts
import org.linhome.customisation.Theme
import org.linhome.entities.Action
import org.linhome.entities.Device
import org.linhome.store.DeviceStore
import org.linhome.ui.call.CallButtonPad
import org.linhome.utils.DialogUtil
import org.linhome.utils.PairDoors
import org.linhome.utils.ZoomArea
import org.linhome.ui.widgets.ZoomPanLayout
import org.linhome.webhooks.CameraAnswer
import org.linhome.webhooks.CameraFailure
import org.linhome.webhooks.CameraSignalling
import org.linhome.webhooks.HttpUrlConnectionTransport
import org.linhome.webhooks.WebhookEvents
import org.linhome.webhooks.Webhooks
import org.linphone.core.tools.Log

/**
 * A camera door's live view: the site's video (WebRTC through the site's relay) in a WebView playing a page of the
 * app's own assets, with native buttons under it, as on the call screens:
 * - the camera's buttons the site runs (`method: site`, a smart lock): the `door_action` webhook, `door` = the
 *   camera's `camera:<id>` address;
 * - the switch button (see [PairDoors]): close this view and call the pair door.
 *
 * It is not a call: nothing goes to History. The page makes the offer; the app sends it to the camera's `webrtc` URL
 * with the site's webhook key ([CameraSignalling]) and hands the answer back. The key never reaches the page.
 */
class CameraActivity : GenericActivity() {

    companion object {
        /** The share of the screen's width the video may take, as on the call screens (their 94%). */
        private const val VIDEO_WIDTH = 0.94f
        private const val TAG = "[CameraActivity]"
        private const val EXTRA_ADDRESS = "camera_address"
        private const val PAGE = "file:///android_asset/camera/player.html"

        fun start(context: Context, camera: Device) {
            val intent = Intent(context, CameraActivity::class.java).putExtra(EXTRA_ADDRESS, camera.address)
            if (context !is android.app.Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val transport = HttpUrlConnectionTransport(connectTimeoutMs = 10_000, readTimeoutMs = 15_000)

    private lateinit var camera: Device
    private var pair: Device? = null
    private var siteId: String? = null

    private lateinit var webView: WebView
    /** The video and the status over it, in the video's box (rounded). */
    private lateinit var videoFrame: FrameLayout
    private lateinit var zoom: ZoomPanLayout
    /** The camera's start_zoomed has been applied (once, when the video first plays). */
    private var openedZoomed = false
    private lateinit var overlay: LinearLayout
    private lateinit var progress: ProgressBar
    private lateinit var status: TextView
    private lateinit var retry: Button
    private lateinit var pad: CallButtonPad
    private var sound: CallButtonPad.Control? = null

    private var muted = true
    private var failed = false
    private var stopped = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val found = DeviceStore.findByDoorAddress(intent.getStringExtra(EXTRA_ADDRESS))
        if (found == null || !found.isCamera()) {
            Log.w("$TAG No camera door for ${intent.getStringExtra(EXTRA_ADDRESS)}")
            finish()
            return
        }
        camera = found
        pair = DeviceStore.pairOf(found)
        siteId = Webhooks.siteForDoor(found.address)?.id
        setContentView(buildLayout())
        showButtons()
        startVideo()
    }

    override fun onStart() {
        super.onStart()
        if (stopped && ::webView.isInitialized) {
            stopped = false
            startVideo()
        }
    }

    override fun onStop() {
        // No video (nor its data) while the view isn't on screen; it starts again when it is.
        if (::webView.isInitialized && !isFinishing) {
            stopped = true
            webView.evaluateJavascript("window.adonisStop && adonisStop()", null)
        }
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        if (::webView.isInitialized) {
            webView.removeJavascriptInterface("AdonisCamera")
            webView.destroy()
        }
        super.onDestroy()
    }

    // ---------- video ----------

    private fun startVideo() {
        failed = false
        showStatus(Texts.get("camera_connecting"), loading = true)
        webView.loadUrl(PAGE)
    }

    /** What the page calls. Runs on a WebView thread: everything goes to the main thread. */
    private inner class Bridge {
        @JavascriptInterface
        fun offer(sdp: String, unused: String) {
            scope.launch { onOffer(sdp) }
        }

        @JavascriptInterface
        fun failed(kind: String, detail: String) {
            scope.launch {
                Log.w("$TAG The page reported $kind ${detail.take(200)}")
                showFailure(CameraFailure.NO_VIDEO, null)
            }
        }

        @JavascriptInterface
        fun size(width: String, height: String) {
            val w = width.toIntOrNull() ?: return
            val h = height.toIntOrNull() ?: return
            if (w > 0 && h > 0) scope.launch { zoom.pictureRatio = w.toFloat() / h }
        }

        /** A still of the picture (base64 JPEG), taken once a view: the camera's image in the door list. */
        @JavascriptInterface
        fun snapshot(jpegBase64: String, unused: String) {
            scope.launch { saveSnapshot(jpegBase64) }
        }

        @JavascriptInterface
        fun state(state: String, unused: String) {
            scope.launch {
                if (state == "playing" && !failed) hideStatus()
            }
        }
    }

    /**
     * Keeps the page's still as the camera's picture (its [Device.thumbNail], as a door's last call snapshot): the
     * door list shows it in place of the camera icon. Written to a temporary file first, so the list never reads half
     * an image.
     */
    private suspend fun saveSnapshot(jpegBase64: String) {
        val target = camera.thumbNail
        val saved = withContext(Dispatchers.IO) {
            runCatching {
                val bytes = android.util.Base64.decode(jpegBase64, android.util.Base64.DEFAULT)
                if (bytes.size < 64 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return@runCatching false
                target.parentFile?.mkdirs()
                val temp = java.io.File(target.parentFile, "${target.name}.tmp")
                temp.writeBytes(bytes)
                temp.renameTo(target) || run { temp.copyTo(target, overwrite = true); temp.delete(); true }
            }.onFailure { Log.w("$TAG Could not keep the camera's picture: $it") }.getOrDefault(false)
        }
        if (saved) DeviceStore.mutableDevices?.postValue(DeviceStore.devices)
    }

    private suspend fun onOffer(sdp: String) {
        val config = Webhooks.config(siteId)
        val answer = withContext(Dispatchers.IO) {
            CameraSignalling.offer(transport, config, camera.webrtcUrl, sdp)
        }
        if (isFinishing || isDestroyed) return
        when (answer) {
            is CameraAnswer.Sdp -> {
                showStatus(Texts.get("camera_connecting"), loading = true)
                webView.evaluateJavascript("adonisAnswer(${JSONObject.quote(answer.sdp)})", null)
            }
            is CameraAnswer.Failed -> {
                Log.w("$TAG Signalling failed: ${answer.failure} ${answer.status ?: ""} ${answer.reason ?: ""}")
                showFailure(answer.failure, answer.reason)
            }
        }
    }

    private fun showFailure(failure: CameraFailure, reason: String?) {
        if (failed) return
        failed = true
        webView.evaluateJavascript("window.adonisStop && adonisStop()", null)
        val text = when (failure) {
            CameraFailure.NO_CONNECTION -> Texts.get("action_site_unavailable", camera.name)
            CameraFailure.NO_VIDEO_LINK -> Texts.get("camera_error_no_link")
            CameraFailure.UNAUTHORIZED -> Texts.get("camera_error_unauthorized")
            CameraFailure.FORBIDDEN -> Texts.get("camera_error_forbidden")
            CameraFailure.NOT_FOUND -> Texts.get("camera_error_not_found")
            CameraFailure.UNAVAILABLE -> Texts.get("camera_error_unavailable")
            CameraFailure.PORT_BUSY -> Texts.get("camera_error_port_busy")
            CameraFailure.TIMEOUT -> Texts.get("camera_error_timeout")
            CameraFailure.NETWORK -> Texts.get("camera_error_network")
            CameraFailure.BAD_ANSWER -> Texts.get("camera_error_other")
            CameraFailure.NO_VIDEO -> Texts.get("camera_error_no_video")
        }
        showStatus(text, loading = false, canRetry = true)
    }

    private fun showStatus(text: String, loading: Boolean, canRetry: Boolean = false) {
        overlay.visibility = View.VISIBLE
        status.text = text
        progress.visibility = if (loading) View.VISIBLE else View.GONE
        retry.visibility = if (canRetry) View.VISIBLE else View.GONE
    }

    private fun hideStatus() {
        overlay.visibility = View.GONE
        if (!openedZoomed) {
            openedZoomed = true
            if (camera.startZoomed) zoom.setZoomArea(ZoomArea.parse(camera.zoomArea), true)
        }
    }

    private fun setMuted(value: Boolean) {
        muted = value
        sound?.setOff(value)
        webView.evaluateJavascript("window.adonisSetMuted && adonisSetMuted($value)", null)
    }

    // ---------- buttons ----------

    private fun showButtons() {
        // The buttons a camera can have: the site's (a lock) and the switch; nothing goes to it by DTMF.
        val own = camera.actions.orEmpty().filter { it.isSite() || PairDoors.isSwitch(it) }
        val buttons = PairDoors.buttons(
            own, pair != null, pair?.actions.orEmpty().any(PairDoors::isSwitch),
            limit = 1 + CallButtonPad.FLANKED_OTHERS
        )
        val (hero, extras) = CallButtonPad.split(buttons)
        val soundControl = CallButtonPad.Control("icons/speaker", null, "incall_call_button", true, Texts.get("camera_sound")) {
            setMuted(!muted)
        }
        sound = soundControl
        pad.show(
            hero, { press(it) },
            soundControl,
            CallButtonPad.Control("icons/decline", null, "decline_call_button", false, Texts.get("camera_close")) { finish() },
            extras.map { action ->
                CallButtonPad.Control(action.iconName() ?: "icons/door", action.actionText(), "incall_call_button", true,
                    action.actionText() ?: action.typeName() ?: "") { press(action) }
            }
        )
        soundControl.setOff(true)
    }

    private fun press(action: Action) {
        if (PairDoors.isSwitch(action)) {
            switchToPair()
            return
        }
        siteAction(action)
    }

    /** Back to the pair door: this view closes and the door is called (a camera pair opens its own view). */
    private fun switchToPair() {
        val target = pair ?: return
        Compatibility.vibrateActionFeedback()
        Log.i("$TAG Switch from ${camera.name} to its pair door ${target.name}")
        finish()
        target.call()
    }

    /** A button the site runs: the `door_action` webhook for the camera's door; nothing else is sent. */
    private fun siteAction(action: Action) {
        val name = action.actionText() ?: Texts.get(action.typeName() ?: "")
        Compatibility.vibrateActionFeedback()
        if (!Webhooks.sends(siteId, WebhookEvents.DOOR_ACTION)) {
            Log.w("$TAG Site action ${action.code} pressed, but this phone sends no door_action webhook to the site")
            DialogUtil.toast("action_site_unavailable", long = true, oneArg = name)
            return
        }
        LinhomeApplication.coreContext.callReporter.onDoorAction(
            null, action.type, action.code, early = false, sent = action.code != null, site = siteId,
            door = camera.address, phase = "camera"
        )
        DialogUtil.toast("action_sent", oneArg = name)
    }

    // ---------- layout ----------

    /**
     * The call screens' layout (see activity_call_in_progress): the header, the door's name and a line under it, the
     * video in the space between, in its own shape, and the buttons at the bottom.
     */
    @SuppressLint("SetJavaScriptEnabled")
    private fun buildLayout(): View {
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val accent = Theme.getColor("color_a")
        val matchWrap = { LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT) }

        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Theme.getGradientColor("dark_light_vertical_gradient")
            fitsSystemWindows = true // the header below the status bar, as on the call screens
        }
        val header = org.linhome.databinding.ChunkCallTopBinding.inflate(layoutInflater, column, false)
        header.executePendingBindings()
        column.addView(header.root, matchWrap().apply { topMargin = dp(10) })

        val title = TextView(this).apply { text = camera.name }
        Theme.apply("view_call_device_name", title)
        column.addView(title, matchWrap().apply { topMargin = dp(10) })
        val subtitle = TextView(this).apply { text = Texts.get("device_camera_stream") }
        Theme.apply("view_call_device_address", subtitle)
        column.addView(subtitle, matchWrap().apply { topMargin = dp(5) })

        // The video: zoomable (pinch, drag, double tap, the door's zoom area), the status over it until it plays.
        videoFrame = VideoFrame(this).apply {
            background = GradientDrawable().apply {
                // The zoom box's own corners (ZoomPanLayout), so no black shows at them.
                cornerRadius = org.linhome.customisation.Customisation.themeConfig.getFloat("arbitrary-values", "video_view_corner_radius", 20.0f) * density
                setColor(Color.BLACK)
            }
            clipToOutline = true
        }
        webView = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            settings.javaScriptEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.domStorageEnabled = false
            settings.allowContentAccess = false
            settings.setGeolocationEnabled(false)
            addJavascriptInterface(Bridge(), "AdonisCamera")
            // Only the app's own page: no navigation anywhere else.
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = true
            }
            // Receive only: the page never gets the camera or the microphone.
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) = request.deny()

                // No grey "play" placeholder before the first frame: a transparent one, the box stays black.
                override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            }
        }
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        // The box: the video's shape (4:3 until the page reports its size), or the zoom area's, as large as fits.
        zoom = ZoomPanLayout(this).apply { widthFraction = VIDEO_WIDTH }
        zoom.addView(webView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        // A tall zoom area takes the room of the camera's name and the line under it.
        zoom.onRoomWanted = { wanted ->
            title.visibility = if (wanted) View.GONE else View.VISIBLE
            subtitle.visibility = if (wanted) View.GONE else View.VISIBLE
        }
        // Opened zoomed only once it plays (hideStatus): the status needs the whole picture's box.
        zoom.setZoomArea(ZoomArea.parse(camera.zoomArea), false)
        videoFrame.addView(zoom, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))

        overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(12), dp(20), dp(12))
            setBackgroundColor(Color.BLACK)
        }
        progress = ProgressBar(this).apply {
            indeterminateTintList = Theme.buildSingleColorStateList("color_a")
        }
        overlay.addView(progress, LinearLayout.LayoutParams(dp(36), dp(36)))
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
        }
        overlay.addView(status, matchWrap().apply { topMargin = dp(10) })
        retry = Button(this).apply {
            text = Texts.get("camera_retry")
            setTextColor(Theme.getColor("color_c"))
            background = GradientDrawable().apply {
                cornerRadius = 22f * density
                setColor(accent)
            }
            isAllCaps = false
            setPadding(dp(24), 0, dp(24), 0)
            setOnClickListener { startVideo() }
        }
        overlay.addView(retry, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(44)).apply { topMargin = dp(12) })
        videoFrame.addView(overlay, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        // The space between the name and the buttons, the video centred in it.
        val middle = FrameLayout(this)
        middle.addView(videoFrame, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        column.addView(middle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8); bottomMargin = dp(8) })

        pad = CallButtonPad(this)
        column.addView(pad, matchWrap().apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(20)
        })
        return column
    }

    /**
     * The video's frame: as large as the zoom box (its first child), every other child (the status) made that size.
     * A plain FrameLayout stretches a lone match-parent child only to its own content (the status in a small square).
     */
    private class VideoFrame(context: Context) : FrameLayout(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val box = getChildAt(0)
            if (box == null) {
                super.onMeasure(widthMeasureSpec, heightMeasureSpec)
                return
            }
            measureChild(box, widthMeasureSpec, heightMeasureSpec)
            val exactWidth = MeasureSpec.makeMeasureSpec(box.measuredWidth, MeasureSpec.EXACTLY)
            val exactHeight = MeasureSpec.makeMeasureSpec(box.measuredHeight, MeasureSpec.EXACTLY)
            for (i in 1 until childCount) {
                val child = getChildAt(i)
                if (child.visibility != View.GONE) child.measure(exactWidth, exactHeight)
            }
            setMeasuredDimension(box.measuredWidth, box.measuredHeight)
        }
    }
}
