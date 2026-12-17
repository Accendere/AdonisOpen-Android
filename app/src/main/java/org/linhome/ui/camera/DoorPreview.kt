/*
 * Copyright (c) 2026 Adonis Open Contributors.
 * This file is part of Adonis Open (fork of linhome-android), licensed under the GNU General Public License v3.0.
 */

package org.linhome.ui.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.linhome.entities.Device
import org.linhome.webhooks.CameraAnswer
import org.linhome.webhooks.CameraSignalling
import org.linhome.webhooks.HttpUrlConnectionTransport
import org.linhome.webhooks.Webhooks
import org.linphone.core.tools.Log

/**
 * A door's preview camera on its ringing screen: a door whose call has no video before it is answered (the Akuvox
 * R20A sends no early media) names a camera of the site, whose signalling URL comes as the door's `preview_webrtc`
 * ([Device.webrtcUrl] of a SIP door). The same page and signalling as [CameraActivity], muted and without buttons or
 * texts: until it plays, and if it fails, the screen shows what it shows without it.
 */
class DoorPreview(
    context: Context,
    private val door: Device,
    /** The page plays: the preview may take the picture's place. */
    private val onPlaying: () -> Unit,
    /** The video's size, once known. */
    private val onSize: (width: Int, height: Int) -> Unit,
) {
    companion object {
        private const val TAG = "[DoorPreview]"
        private const val PAGE = "file:///android_asset/camera/player.html"

        /** Whether [door] has a preview camera: a SIP door with a signalling URL. */
        fun hasPreview(door: Device?): Boolean = door != null && !door.isCamera() && !door.webrtcUrl.isNullOrBlank()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val transport = HttpUrlConnectionTransport(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
    private val siteId = Webhooks.siteForDoor(door.address)?.id
    private var ended = false

    @SuppressLint("SetJavaScriptEnabled")
    val view: WebView = WebView(context).apply {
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
            override fun onPageFinished(view: WebView, url: String) { Log.i("$TAG page loaded") }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) { Log.w("$TAG load error ${request.url} ${error.errorCode} ${error.description}") }
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean { Log.w("$TAG renderer gone, crash=${detail.didCrash()}"); return true }
        }
        // Receive only: the page never gets the camera or the microphone.
        webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) = request.deny()
            override fun getDefaultVideoPoster(): Bitmap = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
            // The page's own warnings and errors; its chatter stays out of the log.
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                if (m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.WARNING || m.messageLevel() == android.webkit.ConsoleMessage.MessageLevel.ERROR) {
                    Log.w("$TAG page ${m.messageLevel()}: ${m.message()} (line ${m.lineNumber()})")
                }
                return true
            }
        }
    }

    fun start() {
        Log.i("$TAG Preview of ${door.name} from ${door.webrtcUrl}")
        view.loadUrl(PAGE)
    }

    /** Stops the video and frees the page; nothing reaches the callbacks after it. */
    fun end() {
        if (ended) return
        ended = true
        scope.cancel()
        view.evaluateJavascript("window.adonisStop && adonisStop()", null)
        view.removeJavascriptInterface("AdonisCamera")
        view.destroy()
    }

    /** What the page calls. Runs on a WebView thread: everything goes to the main thread. */
    private inner class Bridge {
        @JavascriptInterface
        fun offer(sdp: String, unused: String) {
            Log.i("$TAG offer from the page, ${sdp.length} chars")
            scope.launch { onOffer(sdp) }
        }

        @JavascriptInterface
        fun failed(kind: String, detail: String) {
            Log.w("$TAG The page reported $kind ${detail.take(200)}")
        }

        @JavascriptInterface
        fun size(width: String, height: String) {
            val w = width.toIntOrNull() ?: return
            val h = height.toIntOrNull() ?: return
            if (w > 0 && h > 0) scope.launch { if (!ended) onSize(w, h) }
        }

        @JavascriptInterface
        fun snapshot(jpegBase64: String, unused: String) {
            // The call keeps its own snapshot in History.
        }

        @JavascriptInterface
        fun state(state: String, unused: String) {
            Log.i("$TAG state $state")
            if (state == "playing") scope.launch { if (!ended) onPlaying() }
        }
    }

    private suspend fun onOffer(sdp: String) {
        val answer = withContext(Dispatchers.IO) {
            CameraSignalling.offer(transport, Webhooks.config(siteId), door.webrtcUrl, sdp)
        }
        if (ended) return
        when (answer) {
            is CameraAnswer.Sdp -> view.evaluateJavascript("adonisAnswer(${JSONObject.quote(answer.sdp)})", null)
            is CameraAnswer.Failed -> Log.w("$TAG Signalling failed: ${answer.failure} ${answer.status ?: ""} ${answer.reason ?: ""}")
        }
    }
}
