package cz.orbit.quest

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.app.admin.DevicePolicyManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.SharedPreferences
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.util.Log
import android.media.projection.MediaProjectionManager
import android.media.projection.MediaProjection
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URISyntaxException
import java.security.GeneralSecurityException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONException
import org.json.JSONObject
import kotlin.concurrent.thread
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SessionDescription
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.RendererCommon

class MainActivity : Activity() {
    companion object {
        const val ACTION_LOCK = "cz.orbit.quest.action.LOCK"
        const val ACTION_UNLOCK = "cz.orbit.quest.action.UNLOCK"
        const val EXTRA_COMMAND_BASE_URL = "command_base_url"
        const val EXTRA_COMMAND_DEVICE_ID = "command_device_id"
        const val EXTRA_COMMAND_ID = "command_id"
        const val ACTION_RESTORE_LOCK = "cz.orbit.quest.action.RESTORE_LOCK"
        const val PAIRING_POLL_INTERVAL_MS = 3_000L
        const val PREFS = "orbit_quest"
        const val PAIRED_BACKEND_URL = "paired_backend_url"
        const val PENDING_BACKEND_URL = "pending_backend_url"
        const val PAIRING_PIN = "pairing_pin"
        const val PAIRING_NONCE = "pairing_nonce"
        const val DEVICE_NAME = "device_name"
        const val PENDING_PAIRING_ID = "pending_pairing_id"
        const val LOCKED = "locked"
        private const val LOCKED_APP_PACKAGES = "locked_app_packages"
        const val SCREEN_CAPTURE_REQUEST = 1001
        const val ACTION_SHOW_UPDATE_PROGRESS = "cz.orbit.quest.action.SHOW_UPDATE_PROGRESS"
        const val ACTION_START_SCREEN_CAPTURE = "cz.orbit.quest.action.START_SCREEN_CAPTURE"
        const val ACTION_START_WEB_RECEIVE = "cz.orbit.quest.action.START_WEB_RECEIVE"
        const val ACTION_STOP_WEB_RECEIVE = "cz.orbit.quest.action.STOP_WEB_RECEIVE"
        const val EXTRA_WEB_OFFER = "web_offer"
        const val EXTRA_WEB_CANDIDATES = "web_candidates"
        private const val AUTO_CLOSE_DELAY_MS = 1_500L
        private const val UPDATE_RESULT_AUTO_CLOSE_DELAY_MS = 5_000L
    }

    private fun readCandidates(value: String?, target: MutableList<org.webrtc.IceCandidate>) {
        if (value.isNullOrBlank()) return
        try {
            val candidates = org.json.JSONArray(value)
            for (index in 0 until candidates.length()) {
                val candidate = candidates.getJSONObject(index)
                target += org.webrtc.IceCandidate(
                    candidate.optString("sdpMid"),
                    candidate.getInt("sdpMLineIndex"),
                    candidate.getString("candidate"),
                )
            }
        } catch (error: JSONException) {
            Log.w("OrbitQuest", "Předané ICE kandidáty mají neplatný formát.", error)
        }
    }

    private val preferences: SharedPreferences by lazy {
        getSharedPreferences(PREFS, MODE_PRIVATE)
    }
    private lateinit var backendUrl: EditText
    private lateinit var deviceName: EditText
    private lateinit var status: TextView
    private lateinit var pairButton: Button
    private lateinit var resetButton: Button
    private lateinit var pairingPinLabel: TextView
    private lateinit var pairingPinText: TextView
    private lateinit var lockOverlay: TextView
    private lateinit var mainContent: FrameLayout
    private lateinit var mainScroll: ScrollView
    private val pairingHandler = Handler(Looper.getMainLooper())
    private val autoCloseHandler = Handler(Looper.getMainLooper())
    private val autoCloseTask = Runnable { closeIfIdle() }
    private val pairingPollInFlight = AtomicBoolean(false)
    private val serialNumber by lazy {
        Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID) ?: UUID.randomUUID().toString()
    }
    private lateinit var pairingPin: String
    private lateinit var nonce: String
    private var signalingSocket: WebSocket? = null
    private var peerConnection: PeerConnection? = null
    private var screenCapturer: ScreenCapturerAndroid? = null
    private var videoSource: VideoSource? = null
    private var eglBase: EglBase? = null
    private var surfaceTextureHelper: SurfaceTextureHelper? = null
    private var pendingOffer: SessionDescription? = null
    @Volatile
    private var pendingWebToHeadsetOffer: SessionDescription? = null
    private var pendingCapture: Pair<SessionDescription, Intent>? = null
    private val pendingRemoteCandidates = mutableListOf<org.webrtc.IceCandidate>()
    private var remoteDescriptionReady = false
    private var stoppingCapture = false
    private var screenCaptureServiceReady = false
    private var remoteResetReceiverRegistered = false
    private val remoteResetReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != PairingReset.ACTION_REMOTE_RESET) return
            stopWebToHeadset()
            signalingSocket?.close(1000, "Pairing reset")
            signalingSocket = null
            stopScreenShare()
            pairingPinText.text = "----"
            status.text = if (intent.getBooleanExtra("server_removed", false)) {
                "Stav: zařízení bylo odebráno ze serveru."
            } else {
                "Stav: připojení bylo resetováno."
            }
            updatePairingControls()
        }
    }
    private var peerFactory: PeerConnectionFactory? = null
    private var screenCapturePromptInFlight = false
    private var webToHeadsetPeerConnection: PeerConnection? = null
    private var webToHeadsetVideoTrack: org.webrtc.VideoTrack? = null
    private var webToHeadsetRemoteDescriptionReady = false
    private val pendingWebToHeadsetCandidates = mutableListOf<org.webrtc.IceCandidate>()
    private var renderEglBase: EglBase? = null
    private var remoteRenderer: SurfaceViewRenderer? = null
    private var updateProgressCommandId: String? = null
    private var updateProgressBar: ProgressBar? = null
    private var updateProgressMessage: TextView? = null
    private var updateProgressPercent: TextView? = null
    private var updateProgressReceiverRegistered = false
    private val updateProgressReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.getStringExtra(CommandExecutionService.EXTRA_UPDATE_COMMAND_ID) != updateProgressCommandId) return
            renderUpdateProgress(
                intent.getIntExtra(CommandExecutionService.EXTRA_UPDATE_PROGRESS, 0),
                intent.getStringExtra(CommandExecutionService.EXTRA_UPDATE_MESSAGE).orEmpty(),
                intent.getBooleanExtra(CommandExecutionService.EXTRA_UPDATE_INDETERMINATE, false),
            )
            if (intent.getBooleanExtra(
                    CommandExecutionService.EXTRA_UPDATE_IN_PROGRESS,
                    preferences.getBoolean(CommandExecutionService.PREF_UPDATE_IN_PROGRESS, false),
                )
            ) {
                autoCloseHandler.removeCallbacks(autoCloseTask)
            } else {
                scheduleAutoClose(UPDATE_RESULT_AUTO_CLOSE_DELAY_MS)
            }
        }
    }
    private var iceServers = listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pairingPin = preferences.getString(PAIRING_PIN, null) ?: (1000..9999).random().toString().also {
            preferences.edit().putString(PAIRING_PIN, it).apply()
        }
        nonce = preferences.getString(PAIRING_NONCE, null) ?: (UUID.randomUUID().toString().replace("-", "") +
            UUID.randomUUID().toString().replace("-", "")).also {
            preferences.edit().putString(PAIRING_NONCE, it).apply()
        }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(this).createInitializationOptions()
        )
        peerFactory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(null, true, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(null))
            .createPeerConnectionFactory()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 32)
        }
        val scroll = ScrollView(this).apply { addView(root) }
        mainScroll = scroll

        root.addView(label("ORBIT QUEST / PROTOTYP"))
        root.addView(title("Párování headsetu"))
        root.addView(description("Tato obrazovka slouží ke konfiguraci a prvnímu oprávnění sdílení obrazovky."))

        backendUrl = input("URL backendu", "http://192.168.1.100:8000")
        deviceName = input("Název headsetu", "Quest")
        backendUrl.setText(preferences.getString(PAIRED_BACKEND_URL, null)
            ?: preferences.getString(PENDING_BACKEND_URL, null)
            ?: backendUrl.text)
        deviceName.setText(preferences.getString(DEVICE_NAME, null) ?: deviceName.text)
        root.addView(backendUrl)
        root.addView(deviceName)

        pairingPinLabel = label("PIN PRO PÁROVÁNÍ").apply {
            setPadding(0, 32, 0, 4)
        }
        root.addView(pairingPinLabel)
        pairingPinText = TextView(this).apply {
            text = pairingPin
            textSize = 42f
            gravity = Gravity.CENTER
            setTextColor(0xff218c83.toInt())
            setPadding(0, 8, 0, 24)
        }
        root.addView(pairingPinText)

        pairButton = Button(this).apply {
            text = if (isPaired()) "Obnovit zabezpečené párování" else "Spárovat headset"
            setOnClickListener {
                if (isPaired()) startSecurityPinEnrollment() else sendDiscovery()
            }
        }
        root.addView(pairButton)
        resetButton = Button(this).apply {
            text = "Reset"
            setOnClickListener { promptResetPairing() }
        }
        root.addView(resetButton)

        status = description(if (isPaired()) {
            "Stav: spárováno, připojuji se k backendu..."
        } else {
            "Stav: párování a reset se provádí v aplikaci Orbit Setup."
        })
        status.setPadding(0, 24, 0, 0)
        root.addView(status)
        lockOverlay = TextView(this).apply {
            text = "ORBIT QUEST\n\nZařízení je uzamčené.\nOdemknout lze pouze z webové administrace."
            textSize = 24f
            gravity = Gravity.CENTER
            setTextColor(0xffffffff.toInt())
            setBackgroundColor(0xff101820.toInt())
            isClickable = true
            visibility = View.GONE
        }
        val renderer = SurfaceViewRenderer(this).also {
            renderEglBase = EglBase.create()
            it.init(renderEglBase!!.eglBaseContext, null)
            it.setEnableHardwareScaler(true)
            it.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FIT)
            it.visibility = View.GONE
            remoteRenderer = it
        }
        val rendererContainer = FrameLayout(this).apply {
            setBackgroundColor(0xff000000.toInt())
            addView(renderer, FrameLayout.LayoutParams(-1, -1))
        }
        val content = FrameLayout(this).apply {
            addView(rendererContainer, FrameLayout.LayoutParams(-1, -1).apply {
                gravity = Gravity.CENTER
            })
            addView(scroll, FrameLayout.LayoutParams(-1, -1))
            addView(lockOverlay, FrameLayout.LayoutParams(-1, -1))
        }
        mainContent = content
        setContentView(content)
        val updateProgressFilter = IntentFilter(CommandExecutionService.ACTION_UPDATE_PROGRESS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(updateProgressReceiver, updateProgressFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(updateProgressReceiver, updateProgressFilter)
        }
        updateProgressReceiverRegistered = true
        updatePairingControls()
        if (preferences.getBoolean(LOCKED, false)) {
            window.decorView.post { enterKioskMode() }
        }
        handleCommandIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        autoCloseHandler.removeCallbacks(autoCloseTask)
        handleCommandIntent(intent)
        scheduleAutoClose()
    }

    override fun onStart() {
        super.onStart()
        val resetFilter = IntentFilter(PairingReset.ACTION_REMOTE_RESET)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(remoteResetReceiver, resetFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(remoteResetReceiver, resetFilter)
        }
        remoteResetReceiverRegistered = true
        when {
            isPaired() -> {
                startAgentService()
                startScreenCaptureService()
                if (
                    intent?.action != ACTION_START_WEB_RECEIVE
                    && intent?.action != ACTION_START_SCREEN_CAPTURE
                    && intent?.action != ACTION_SHOW_UPDATE_PROGRESS
                    && intent?.action != ACTION_RESTORE_LOCK
                ) {
                    requestScreenCapturePermissionIfNeeded()
                }
            }
        }
        if (isPaired() && signalingSocket == null) loadIceServersAndConnect()
        if (pendingPairingId() != null) {
            pairingHandler.removeCallbacks(pairingPollTask)
            pairingHandler.post(pairingPollTask)
        }
        scheduleAutoClose()
    }

    override fun onResume() {
        super.onResume()
        scheduleAutoClose()
    }

    override fun onStop() {
        pairingHandler.removeCallbacks(pairingPollTask)
        if (remoteResetReceiverRegistered) {
            unregisterReceiver(remoteResetReceiver)
            remoteResetReceiverRegistered = false
        }
        super.onStop()
    }

    override fun onDestroy() {
        autoCloseHandler.removeCallbacks(autoCloseTask)
        stopWebToHeadset()
        signalingSocket?.close(1000, "Activity destroyed")
        signalingSocket = null
        remoteRenderer?.release()
        renderEglBase?.release()
        peerFactory?.dispose()
        peerFactory = null
        if (updateProgressReceiverRegistered) {
            unregisterReceiver(updateProgressReceiver)
            updateProgressReceiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != SCREEN_CAPTURE_REQUEST || resultCode != RESULT_OK || data == null) {
            screenCapturePromptInFlight = false
            pendingOffer = null
            pendingCapture = null
            pendingRemoteCandidates.clear()
            remoteDescriptionReady = false
            ScreenCaptureForegroundService.setScreenCapturePermissionActive(false)
            scheduleAutoClose()
            return
        }
        screenCapturePromptInFlight = false
        val offer = pendingOffer
        pendingOffer = null
        ScreenCaptureForegroundService.setScreenCapturePermissionActive(true)
        signalingSocket?.close(1000, "Předávám živý obraz službě")
        signalingSocket = null
        startBackgroundScreenCaptureService(data, offer, pendingRemoteCandidates)
        closeIfIdle()
    }

    private fun connectSignaling() {
        if (signalingSocket != null) return
        val baseUrl = preferences.getString(PAIRED_BACKEND_URL, null).orEmpty()
        val wsUrl = baseUrl.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") +
            "/api/webrtc/" + java.net.URLEncoder.encode(serialNumber, "UTF-8")
        signalingSocket = OkHttpClient().newWebSocket(Request.Builder().url(wsUrl).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"type":"device"}""")
                runOnUiThread {
                    pendingWebToHeadsetOffer?.let {
                        pendingWebToHeadsetOffer = null
                        startWebToHeadset(it)
                    }
                    status.text = "Stav: headset je připravený pro živé sdílení."
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    val message = JSONObject(text)
                    val direction = message.optString("direction", "headset_to_web")
                    when (message.getString("type")) {
                        "offer" -> if (direction == "web_to_headset") {
                            val offer = SessionDescription(SessionDescription.Type.OFFER, message.getString("sdp"))
                            pendingWebToHeadsetOffer = offer
                            autoCloseHandler.removeCallbacks(autoCloseTask)
                            runOnUiThread {
                                if (pendingWebToHeadsetOffer === offer) {
                                    pendingWebToHeadsetOffer = null
                                    startWebToHeadset(offer)
                                }
                            }
                        } else runOnUiThread {
                            status.text = "Stav: web žádá o sdílení obrazovky..."
                            pendingOffer = SessionDescription(SessionDescription.Type.OFFER, message.getString("sdp"))
                            if (!screenCapturePromptInFlight) {
                                val projection = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                                screenCapturePromptInFlight = true
                                startActivityForResult(projection.createScreenCaptureIntent(), SCREEN_CAPTURE_REQUEST)
                            }
                        }
                        "candidate" -> {
                            val candidate = message.getJSONObject("candidate")
                            val iceCandidate = org.webrtc.IceCandidate(
                                candidate.optString("sdpMid"),
                                candidate.getInt("sdpMLineIndex"),
                                candidate.getString("candidate")
                            )
                            if (direction == "web_to_headset") {
                                if (webToHeadsetPeerConnection == null || !webToHeadsetRemoteDescriptionReady) pendingWebToHeadsetCandidates += iceCandidate
                                else webToHeadsetPeerConnection?.addIceCandidate(iceCandidate)
                            } else runOnUiThread {
                                val connection = peerConnection
                                if (connection == null || !remoteDescriptionReady) pendingRemoteCandidates += iceCandidate
                                else connection.addIceCandidate(iceCandidate)
                            }
                        }
                        "hangup" -> if (direction == "web_to_headset") {
                            runOnUiThread { closeWebToHeadsetWindow() }
                        } else {
                            runOnUiThread { stopPeerConnection() }
                        }
                    }

                } catch (error: JSONException) {
                    Log.w("OrbitQuest", "Neplatná WebRTC signalizace.", error)
                }
            }

            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                runOnUiThread { status.text = "Stav: živé sdílení není dostupné." }
                Log.w("OrbitQuest", "WebRTC signalizace se nepodařila.", error)
                signalingSocket = null
            }
        })
    }

    private fun startWebToHeadset(offer: SessionDescription) {
        autoCloseHandler.removeCallbacks(autoCloseTask)
        val factory = peerFactory ?: return
        stopWebToHeadset()
        runOnUiThread {
            mainScroll.visibility = View.GONE
            remoteRenderer?.visibility = View.VISIBLE
        }
        webToHeadsetPeerConnection = factory.createPeerConnection(
            PeerConnection.RTCConfiguration(iceServers),
            object : PeerConnection.Observer {
                override fun onTrack(transceiver: org.webrtc.RtpTransceiver) {
                    (transceiver.receiver.track() as? org.webrtc.VideoTrack)?.let { track ->
                        webToHeadsetVideoTrack = track
                        remoteRenderer?.let(track::addSink)
                    }
                }
                override fun onIceCandidate(candidate: org.webrtc.IceCandidate) {
                    signalingSocket?.send("""{"type":"candidate","direction":"web_to_headset","candidate":{"sdpMid":${json(candidate.sdpMid ?: "")},"sdpMLineIndex":${candidate.sdpMLineIndex},"candidate":${json(candidate.sdp)}}}""")
                }
                override fun onSignalingChange(newState: PeerConnection.SignalingState) {}
                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {}
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
                override fun onIceCandidatesRemoved(candidates: Array<out org.webrtc.IceCandidate>) {}
                override fun onAddStream(stream: org.webrtc.MediaStream) {}
                override fun onRemoveStream(stream: org.webrtc.MediaStream) {}
                override fun onDataChannel(dataChannel: org.webrtc.DataChannel) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(receiver: org.webrtc.RtpReceiver, mediaStreams: Array<out org.webrtc.MediaStream>) {}
            },
        )
        webToHeadsetPeerConnection?.setRemoteDescription(object : SdpObserver() {
            override fun onSetSuccess() {
                webToHeadsetRemoteDescriptionReady = true
                pendingWebToHeadsetCandidates.forEach { webToHeadsetPeerConnection?.addIceCandidate(it) }
                pendingWebToHeadsetCandidates.clear()
                webToHeadsetPeerConnection?.createAnswer(object : SdpObserver() {
                    override fun onCreateSuccess(description: SessionDescription) {
                        webToHeadsetPeerConnection?.setLocalDescription(object : SdpObserver() {
                            override fun onSetSuccess() {
                                signalingSocket?.send("""{"type":"answer","direction":"web_to_headset","sdp":${json(description.description)}}""")
                            }
                        }, description)
                    }
                }, MediaConstraints())
            }
        }, offer)
    }

    private fun stopWebToHeadset() {
        pendingWebToHeadsetOffer = null
        remoteRenderer?.let { webToHeadsetVideoTrack?.removeSink(it) }
        webToHeadsetVideoTrack = null
        webToHeadsetPeerConnection?.close()
        webToHeadsetPeerConnection = null
        pendingWebToHeadsetCandidates.clear()
        webToHeadsetRemoteDescriptionReady = false
        remoteRenderer?.visibility = View.GONE
        if (::mainScroll.isInitialized) mainScroll.visibility = View.VISIBLE
    }

    private fun closeWebToHeadsetWindow() {
        stopWebToHeadset()
        scheduleAutoClose()
    }

    private fun loadIceServersAndConnect() {
        val baseUrl = preferences.getString(PAIRED_BACKEND_URL, null).orEmpty()
        if (baseUrl.isBlank()) return
        thread {
            try {
                val connection = (URI("$baseUrl/api/webrtc/config").toURL()
                    .openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 5000
                }
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("Backend vrátil HTTP $code.")
                val servers = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                    .getJSONArray("ice_servers")
                val parsed = (0 until servers.length()).map { index ->
                    val server = servers.getJSONObject(index)
                    val urls = server.get("urls")
                    val builder = if (urls is org.json.JSONArray) {
                        PeerConnection.IceServer.builder((0 until urls.length()).map { urls.getString(it) })
                    } else {
                        PeerConnection.IceServer.builder(urls.toString())
                    }
                    if (server.has("username")) builder.setUsername(server.getString("username"))
                    if (server.has("credential")) builder.setPassword(server.getString("credential"))
                    builder.createIceServer()
                }
                if (parsed.isNotEmpty()) iceServers = parsed
                connection.disconnect()
            } catch (error: IOException) {
                Log.w("OrbitQuest", "Konfigurace ICE se nepodařila načíst, používám STUN.", error)
            } catch (error: JSONException) {
                Log.w("OrbitQuest", "Konfigurace ICE má neplatný formát, používám STUN.", error)
            } catch (error: URISyntaxException) {
                Log.w("OrbitQuest", "URL konfigurace ICE není platná.", error)
            } finally {
                runOnUiThread { connectSignaling() }
            }
        }
    }

    private fun startScreenCaptureService() {
        val serviceIntent = Intent(this, ScreenCaptureForegroundService::class.java)
        ScreenCaptureForegroundService.onForegroundReady = {
            runOnUiThread {
                screenCaptureServiceReady = true
                startPendingCapture()
            }
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
        } catch (error: SecurityException) {
            status.text = "Stav: Android nepovolil službu pro sdílení obrazovky."
            Log.e("OrbitQuest", "Foreground service pro sdílení se nepodařilo spustit.", error)
        }
    }

    private fun startPendingCapture() {
        val capture = pendingCapture ?: return
        if (!screenCaptureServiceReady || isFinishing) return
        pendingCapture = null
        startScreenShareCapture(capture.first, capture.second)
    }

    private fun startScreenShareCapture(offer: SessionDescription, permissionData: Intent) {
        val factory = peerFactory ?: return
        stopPeerConnection()
        remoteDescriptionReady = false
        if (screenCapturer == null || videoSource == null || surfaceTextureHelper == null || eglBase == null) {
            eglBase = EglBase.create()
            videoSource = factory.createVideoSource(false)
            screenCapturer = ScreenCapturerAndroid(permissionData, object : MediaProjection.Callback() {
                override fun onStop() {
                    stopScreenShare()
                }
            })
            surfaceTextureHelper = SurfaceTextureHelper.create("ScreenCapture", eglBase!!.eglBaseContext)
            screenCapturer?.initialize(
                surfaceTextureHelper,
                this,
                videoSource!!.capturerObserver
            )
            try {
                screenCapturer?.startCapture(1280, 720, 15)
            } catch (error: SecurityException) {
                stopScreenShare()
                status.text = "Stav: Android nepovolil sdílení obrazovky."
                Log.e("OrbitQuest", "MediaProjection se nepodařilo spustit.", error)
                return
            }
        }
        val videoTrack = factory.createVideoTrack("screen", videoSource)
        val configuration = PeerConnection.RTCConfiguration(iceServers)
        peerConnection = factory.createPeerConnection(configuration, object : PeerConnection.Observer {
            override fun onIceCandidate(candidate: org.webrtc.IceCandidate) {
                signalingSocket?.send("""{"type":"candidate","candidate":{"sdpMid":${json(candidate.sdpMid ?: "")},"sdpMLineIndex":${candidate.sdpMLineIndex},"candidate":${json(candidate.sdp)}}}""")
            }
            override fun onSignalingChange(newState: PeerConnection.SignalingState) {
                Log.i("OrbitQuest", "WebRTC signaling stav: $newState")
            }
            override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
                Log.i("OrbitQuest", "WebRTC ICE stav: $newState")
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) {}
            override fun onIceCandidatesRemoved(candidates: Array<out org.webrtc.IceCandidate>) {}
            override fun onAddStream(stream: org.webrtc.MediaStream) {}
            override fun onRemoveStream(stream: org.webrtc.MediaStream) {}
            override fun onDataChannel(dataChannel: org.webrtc.DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: org.webrtc.RtpReceiver, mediaStreams: Array<out org.webrtc.MediaStream>) {}
        })
        peerConnection?.addTrack(videoTrack, listOf("screen"))
        peerConnection?.setRemoteDescription(object : SdpObserver() {
            override fun onSetSuccess() {
                remoteDescriptionReady = true
                pendingRemoteCandidates.forEach { peerConnection?.addIceCandidate(it) }
                pendingRemoteCandidates.clear()
                peerConnection?.createAnswer(object : SdpObserver() {
                    override fun onCreateSuccess(description: SessionDescription) {
                        peerConnection?.setLocalDescription(object : SdpObserver() {
                            override fun onSetSuccess() {
                                signalingSocket?.send("""{"type":"answer","sdp":${json(description.description)}}""")
                            }
                            override fun onSetFailure(error: String) {
                                sendWebRtcError("Nastavení lokálního SDP selhalo: $error")
                                super.onSetFailure(error)
                            }
                        }, description)
                    }
                    override fun onCreateFailure(error: String) {
                        sendWebRtcError("Vytvoření SDP odpovědi selhalo: $error")
                        super.onCreateFailure(error)
                    }
                }, MediaConstraints())
            }
            override fun onSetFailure(error: String) {
                sendWebRtcError("Nastavení vzdáleného SDP selhalo: $error")
                super.onSetFailure(error)
            }
        }, offer)
    }

    private fun stopPeerConnection() {
        peerConnection?.close()
        peerConnection = null
        pendingRemoteCandidates.clear()
        remoteDescriptionReady = false
    }

    private fun stopScreenShare(stopForegroundService: Boolean = true) {
        if (stoppingCapture) return
        stoppingCapture = true
        try {
            screenCapturer?.stopCapture()
        } finally {
            screenCapturer?.dispose()
            screenCapturer = null
            surfaceTextureHelper?.dispose()
            surfaceTextureHelper = null
            stopPeerConnection()
            videoSource?.dispose()
            videoSource = null
            eglBase?.release()
            eglBase = null
            if (stopForegroundService) {
                stopService(Intent(this, ScreenCaptureForegroundService::class.java))
            }
            screenCaptureServiceReady = false
            pendingCapture = null
            pendingRemoteCandidates.clear()
            remoteDescriptionReady = false
            stoppingCapture = false
        }
    }

    private fun sendWebRtcError(message: String) {
        signalingSocket?.send("""{"type":"error","message":${json(message)}}""")
        runOnUiThread { status.text = "Stav: $message" }
    }

    private fun sendDiscovery(reenroll: Boolean = false) {
        if (isPaired() && !reenroll) return
        val baseUrl = backendUrl.text.toString().trim().trimEnd('/')
        val name = deviceName.text.toString().trim()
        if (baseUrl.isBlank() || name.isBlank()) {
            status.text = "Vyplňte URL backendu a název headsetu."
            return
        }
        if (!baseUrl.startsWith("https://", ignoreCase = true)) {
            status.text = "Pro bezpečné párování a stažení PINu použijte HTTPS."
            return
        }
        preferences.edit()
            .putString(PENDING_BACKEND_URL, baseUrl)
            .putString(DEVICE_NAME, name)
            .apply()
        pairButton.isEnabled = false
        status.text = "Stav: odesílám discovery..."
        thread {
            try {
                val url = URI("$baseUrl/api/pairing/discover").toURL()
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.instanceFollowRedirects = false
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                val publicKey = SecurityPinCrypto.publicKey()
                val payload = """{"name":${json(name)},"serial_number":${json(serialNumber)},"model":"Meta Quest 2","nonce":"$nonce","pin":"$pairingPin","device_public_key":"$publicKey"}"""
                connection.outputStream.use { it.write(payload.toByteArray()) }
                val code = connection.responseCode
                val responseBody = if (code in 200..299) {
                    connection.inputStream.bufferedReader().use { it.readText() }
                } else {
                    null
                }
                if (responseBody == null) {
                    throw IOException("Backend vrátil HTTP $code.")
                }
                val pairingId = JSONObject(responseBody).getString("id")
                preferences.edit().putString(PENDING_PAIRING_ID, pairingId).apply()
                connection.disconnect()
                runOnUiThread {
                    status.text = "Stav: discovery odesláno. Ve webu potvrďte PIN $pairingPin."
                    updatePairingControls()
                    pairingHandler.removeCallbacks(pairingPollTask)
                    pairingHandler.post(pairingPollTask)
                }
            } catch (error: IOException) {
                runOnUiThread {
                    status.text = "Stav: odeslání selhalo: ${error.message ?: "neznámá chyba"}"
                    updatePairingControls()
                }
            } catch (error: JSONException) {
                runOnUiThread {
                    status.text = "Stav: backend poslal neplatnou odpověď."
                    updatePairingControls()
                    Log.w("OrbitQuest", "Neplatná odpověď discovery.", error)
                }
            } catch (error: URISyntaxException) {
                runOnUiThread {
                    status.text = "Stav: URL backendu není platná."
                    updatePairingControls()
                    Log.w("OrbitQuest", "URL backendu pro discovery není platná.", error)
                }
            } catch (error: GeneralSecurityException) {
                runOnUiThread {
                    status.text = "Stav: zabezpečený klíč headsetu se nepodařilo vytvořit."
                    updatePairingControls()
                    Log.e("OrbitQuest", "Klíč headsetu pro šifrování PINu se nepodařilo vytvořit.", error)
                }
            }
        }
    }

    private fun startSecurityPinEnrollment() {
        if (pendingPairingId() != null) return
        pairingPin = (1000..9999).random().toString()
        nonce = UUID.randomUUID().toString().replace("-", "") +
            UUID.randomUUID().toString().replace("-", "")
        preferences.edit()
            .putString(PAIRING_PIN, pairingPin)
            .putString(PAIRING_NONCE, nonce)
            .apply()
        status.text = "Stav: připravuji zabezpečené párování..."
        sendDiscovery(reenroll = true)
    }

    private val pairingPollTask = object : Runnable {
        override fun run() {
            pollPairingStatus()
            pairingHandler.postDelayed(this, PAIRING_POLL_INTERVAL_MS)
        }
    }

    private fun pollPairingStatus() {
        val baseUrl = preferences.getString(PENDING_BACKEND_URL, null) ?: return
        val pairingId = pendingPairingId() ?: return
        if (!pairingPollInFlight.compareAndSet(false, true)) return
        thread {
            try {
                val connection = (URI("$baseUrl/api/pairing/$pairingId").toURL()
                    .openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5000
                    readTimeout = 5000
                    instanceFollowRedirects = false
                }
                val code = connection.responseCode
                if (code !in 200..299) throw IOException("Backend vrátil HTTP $code.")
                val pairing = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
                connection.disconnect()
                when (pairing.getString("status")) {
                    "confirmed" -> {
                        downloadAndStoreSecurityPin(baseUrl, pairingId)
                        markPaired(baseUrl, pairing.optString("device_id"))
                    }
                    "expired", "rejected" -> clearPendingPairing("Párování vypršelo nebo bylo odmítnuto.")
                }
            } catch (error: IOException) {
                Log.w("OrbitQuest", "Kontrola párování se nepodařila.", error)
            } catch (error: JSONException) {
                Log.w("OrbitQuest", "Neplatná odpověď kontroly párování.", error)
            } catch (error: URISyntaxException) {
                Log.w("OrbitQuest", "URL backendu pro kontrolu párování není platná.", error)
            } catch (error: GeneralSecurityException) {
                Log.e("OrbitQuest", "Bezpečnostní PIN se nepodařilo dešifrovat.", error)
                runOnUiThread { status.text = "Stav: bezpečnostní PIN se nepodařilo dešifrovat." }
            } catch (error: IllegalStateException) {
                Log.e("OrbitQuest", "Bezpečnostní PIN nelze bezpečně uložit.", error)
                runOnUiThread { status.text = "Stav: ${error.message}" }
            } catch (error: IllegalArgumentException) {
                Log.e("OrbitQuest", "Odpověď s bezpečnostním PINem není platná.", error)
                runOnUiThread { status.text = "Stav: odpověď s bezpečnostním PINem není platná." }
            } finally {
                pairingPollInFlight.set(false)
            }
        }
    }

    private fun downloadAndStoreSecurityPin(baseUrl: String, pairingId: String) {
        val connection = (URI("$baseUrl/api/pairing/$pairingId/security-pin").toURL()
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            instanceFollowRedirects = false
        }
        val code = connection.responseCode
        if (code !in 200..299) throw IOException("Stažení bezpečnostního PINu selhalo (HTTP $code).")
        val response = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
        connection.disconnect()
        SecurityPinCrypto.storeEncryptedPin(this, response.getString("encrypted_pin"))
    }

    private fun markPaired(baseUrl: String, deviceId: String) {
        preferences.edit()
            .putString(PAIRED_BACKEND_URL, baseUrl)
            .putString("paired_device_id", deviceId)
            .remove(PENDING_BACKEND_URL)
            .remove(PENDING_PAIRING_ID)
            .remove(PAIRING_PIN)
            .remove(PAIRING_NONCE)
            .apply()
        runOnUiThread {
            pairingHandler.removeCallbacks(pairingPollTask)
            status.text = "Stav: headset je spárovaný a připojený."
            updatePairingControls()
            startAgentService()
            startScreenCaptureService()
            loadIceServersAndConnect()
        }
    }

    private fun clearPendingPairing(message: String) {
        preferences.edit()
            .remove(PENDING_BACKEND_URL)
            .remove(PENDING_PAIRING_ID)
            .apply()
        runOnUiThread {
            pairingHandler.removeCallbacks(pairingPollTask)
            status.text = "Stav: $message Spusťte párování znovu."
            updatePairingControls()
        }
    }

    private fun promptResetPairing() {
        val remainingLockoutMs = SecurityPinCrypto.lockoutRemainingMs(this)
        if (remainingLockoutMs > 0) {
            status.text = "Stav: další pokus bude možný za ${remainingLockoutMs / 60_000 + 1} min."
            return
        }

        val pinInput = EditText(this).apply {
            hint = "6 číslic"
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(6))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Reset připojení")
            .setMessage("Zadejte bezpečnostní PIN nastavený administrátorem.")
            .setView(pinInput)
            .setNegativeButton("Zrušit", null)
            .setPositiveButton("Pokračovat") { _, _ ->
                val enteredPin = pinInput.text.toString()
                if (!enteredPin.matches(Regex("\\d{6}"))) {
                    status.text = "Stav: zadejte šest číslic."
                    return@setPositiveButton
                }
                val configuredPin = try {
                    SecurityPinCrypto.readPin(this)
                } catch (error: GeneralSecurityException) {
                    Log.e("OrbitQuest", "Uložený bezpečnostní PIN nelze přečíst.", error)
                    status.text = "Stav: uložený bezpečnostní PIN nelze přečíst."
                    return@setPositiveButton
                } catch (error: IllegalStateException) {
                    status.text = "Stav: ${error.message}"
                    return@setPositiveButton
                } catch (error: IllegalArgumentException) {
                    Log.e("OrbitQuest", "Uložený bezpečnostní PIN nemá platný formát.", error)
                    status.text = "Stav: uložený bezpečnostní PIN nemá platný formát."
                    return@setPositiveButton
                }
                if (!MessageDigest.isEqual(enteredPin.toByteArray(), configuredPin.toByteArray())) {
                    SecurityPinCrypto.recordFailedAttempt(this)
                    status.text = if (SecurityPinCrypto.lockoutRemainingMs(this) > 0) {
                        "Stav: PIN není správný. Další pokus bude možný za 15 minut."
                    } else {
                        "Stav: PIN není správný."
                    }
                    return@setPositiveButton
                }
                SecurityPinCrypto.clearFailedAttempts(this)
                resetPairing()
            }
            .create()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        pinInput.requestFocus()
        dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    private fun resetPairing() {
        status.text = "Stav: odpojuji headset ze serveru..."
        Thread {
            try {
                DeviceDeregistration.request(this)
            } finally {
                runOnUiThread { finishPairingReset() }
            }
        }.start()
    }

    private fun finishPairingReset() {
        stopService(Intent(this, OrbitAgentService::class.java))
        pairingHandler.removeCallbacks(pairingPollTask)
        signalingSocket?.close(1000, "Pairing reset")
        signalingSocket = null
        stopScreenShare()
        pairingPin = (1000..9999).random().toString()
        nonce = UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", "")
        preferences.edit()
            .remove(PAIRED_BACKEND_URL)
            .remove("paired_device_id")
            .remove("security_pin_ciphertext")
            .remove("security_pin_iv")
            .remove(PENDING_BACKEND_URL)
            .remove(PENDING_PAIRING_ID)
            .putString(PAIRING_PIN, pairingPin)
            .putString(PAIRING_NONCE, nonce)
            .apply()
        PairingReset.notifySetup(this)
        pairingPinText.text = pairingPin
        status.text = "Stav: připravuji nové párování..."
        updatePairingControls()
        window.decorView.postDelayed({ sendDiscovery() }, 500)
    }

    private fun pendingPairingId() = preferences.getString(PENDING_PAIRING_ID, null)

    private fun isPaired() = !preferences.getString(PAIRED_BACKEND_URL, null).isNullOrBlank()

    private fun startAgentService() {
        val serviceIntent = Intent(this, OrbitAgentService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    private fun requestScreenCapturePermissionIfNeeded() {
        if (
            !isPaired()
            || ScreenCaptureForegroundService.hasScreenCapturePermission
            || screenCapturePromptInFlight
        ) return
        screenCapturePromptInFlight = true
        val projection = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(projection.createScreenCaptureIntent(), SCREEN_CAPTURE_REQUEST)
    }

    private fun scheduleAutoClose(delayMs: Long = AUTO_CLOSE_DELAY_MS) {
        autoCloseHandler.removeCallbacks(autoCloseTask)
        autoCloseHandler.postDelayed(autoCloseTask, delayMs)
    }

    private fun closeIfIdle() {
        if (isFinishing || isDestroyed) return
        val hasActiveWork = preferences.getBoolean(LOCKED, false)
            || screenCapturePromptInFlight
            || pendingOffer != null
            || pendingCapture != null
            || pendingWebToHeadsetOffer != null
            || webToHeadsetPeerConnection != null
            || preferences.getBoolean(CommandExecutionService.PREF_UPDATE_IN_PROGRESS, false)
        if (!hasActiveWork) finishAndRemoveTask()
    }

    private fun updatePairingControls() {
        if (!::pairButton.isInitialized) return
        val paired = isPaired()
        val hasSecurityPin = SecurityPinCrypto.hasPin(this)
        val enrollmentPending = pendingPairingId() != null
        pairButton.text = when {
            enrollmentPending -> "Čeká na potvrzení v administraci"
            paired -> if (hasSecurityPin) "Obnovit zabezpečené párování" else "Aktivovat bezpečnostní PIN"
            else -> "Spárovat headset"
        }
        pairButton.isEnabled = !enrollmentPending
        resetButton.visibility = if (paired && hasSecurityPin && !enrollmentPending) View.VISIBLE else View.GONE
        pairingPinLabel.visibility = if (!paired || enrollmentPending) View.VISIBLE else View.GONE
        pairingPinText.visibility = if (!paired || enrollmentPending) View.VISIBLE else View.GONE
        backendUrl.isEnabled = !paired || !hasSecurityPin
        deviceName.isEnabled = !paired || !hasSecurityPin
        backendUrl.visibility = if (!paired || !hasSecurityPin) View.VISIBLE else View.GONE
        deviceName.visibility = if (!paired || !hasSecurityPin) View.VISIBLE else View.GONE
    }

    private fun setKioskMode(locked: Boolean) {
        lockOverlay.visibility = if (locked) View.VISIBLE else View.GONE
        window.decorView.systemUiVisibility = if (locked) {
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
        } else {
            View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    private fun handleCommandIntent(intent: Intent?) {
        when (intent?.action) {
            ACTION_LOCK -> window.decorView.post {
                executeKioskCommand(intent) { enterKioskMode() }
            }
            ACTION_UNLOCK -> window.decorView.post {
                executeKioskCommand(intent) { exitKioskMode() }
            }
            ACTION_RESTORE_LOCK -> window.decorView.post {
                if (preferences.getBoolean(LOCKED, false)) enterKioskMode()
            }
            ACTION_SHOW_UPDATE_PROGRESS -> window.decorView.post { showUpdateProgress(intent) }
            ACTION_START_SCREEN_CAPTURE -> window.decorView.post {
                pendingOffer = intent.getStringExtra(EXTRA_WEB_OFFER)?.let {
                    SessionDescription(SessionDescription.Type.OFFER, it)
                }
                pendingRemoteCandidates.clear()
                readCandidates(intent.getStringExtra(EXTRA_WEB_CANDIDATES), pendingRemoteCandidates)
                if (!screenCapturePromptInFlight) {
                    val projection = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                    screenCapturePromptInFlight = true
                    startActivityForResult(projection.createScreenCaptureIntent(), SCREEN_CAPTURE_REQUEST)
                }
            }
            ACTION_START_WEB_RECEIVE -> window.decorView.post {
                pendingWebToHeadsetOffer = intent.getStringExtra(EXTRA_WEB_OFFER)?.let {
                    SessionDescription(SessionDescription.Type.OFFER, it)
                }
                pendingWebToHeadsetOffer?.let { offer ->
                    if (signalingSocket != null) {
                        pendingWebToHeadsetOffer = null
                        startWebToHeadset(offer)
                    }
                }
            }
            ACTION_STOP_WEB_RECEIVE -> window.decorView.post { closeWebToHeadsetWindow() }
        }
    }

    private fun showUpdateProgress(intent: Intent?) {
        autoCloseHandler.removeCallbacks(autoCloseTask)
        updateProgressCommandId = intent?.getStringExtra(CommandExecutionService.EXTRA_UPDATE_COMMAND_ID)
            ?: preferences.getString(CommandExecutionService.PREF_UPDATE_COMMAND_ID, null)
        val version = intent?.getStringExtra(CommandExecutionService.EXTRA_UPDATE_VERSION)
            ?: preferences.getString(CommandExecutionService.PREF_UPDATE_VERSION, null)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(48, 48, 48, 48)
            setBackgroundColor(0xff101820.toInt())
        }
        root.addView(TextView(this).apply {
            text = "Orbit Agent se aktualizuje"
            textSize = 32f
            gravity = Gravity.CENTER
            setTextColor(0xffffffff.toInt())
        })
        if (!version.isNullOrBlank()) {
            root.addView(TextView(this).apply {
                text = "Verze $version"
                textSize = 20f
                gravity = Gravity.CENTER
                setTextColor(0xffc7d2d9.toInt())
                setPadding(0, 12, 0, 24)
            })
        }
        updateProgressMessage = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(0xffffffff.toInt())
        }
        root.addView(updateProgressMessage)
        updateProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
        }
        root.addView(updateProgressBar, LinearLayout.LayoutParams(-1, 48).apply {
            topMargin = 24
        })
        updateProgressPercent = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
            setTextColor(0xffc7d2d9.toInt())
            setPadding(0, 12, 0, 0)
        }
        root.addView(updateProgressPercent)
        setContentView(root)
        renderUpdateProgress(
            preferences.getInt(CommandExecutionService.PREF_UPDATE_PROGRESS, 0),
            preferences.getString(CommandExecutionService.PREF_UPDATE_MESSAGE, "Připravuji aktualizaci…").orEmpty(),
            preferences.getBoolean(CommandExecutionService.PREF_UPDATE_INDETERMINATE, true),
        )
        if (!preferences.getBoolean(CommandExecutionService.PREF_UPDATE_IN_PROGRESS, false)) {
            scheduleAutoClose(UPDATE_RESULT_AUTO_CLOSE_DELAY_MS)
        }
    }

    private fun renderUpdateProgress(progress: Int, message: String, indeterminate: Boolean) {
        updateProgressBar?.isIndeterminate = indeterminate
        updateProgressBar?.progress = progress.coerceIn(0, 100)
        updateProgressMessage?.text = message
        updateProgressPercent?.text = if (indeterminate) "" else "${progress.coerceIn(0, 100)} %"
    }

    private fun executeKioskCommand(intent: Intent, action: () -> Unit) {
        try {
            action()
            reportCommandResult(intent, "completed", null)
        } catch (error: Exception) {
            Log.w("OrbitQuest", "Kioskový příkaz se nepodařilo vykonat.", error)
            reportCommandResult(intent, "failed", error.message ?: "Neznámá chyba.")
        }
    }

    private fun reportCommandResult(intent: Intent, commandStatus: String, errorMessage: String?) {
        val baseUrl = intent.getStringExtra(EXTRA_COMMAND_BASE_URL) ?: return
        val deviceId = intent.getStringExtra(EXTRA_COMMAND_DEVICE_ID) ?: return
        val commandId = intent.getStringExtra(EXTRA_COMMAND_ID) ?: return
        thread {
            try {
                val connection = (URI("$baseUrl/api/devices/$deviceId/commands/$commandId")
                    .toURL().openConnection() as HttpURLConnection).apply {
                    requestMethod = "PATCH"
                    connectTimeout = 5000
                    readTimeout = 5000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                }
                connection.outputStream.use {
                    it.write(JSONObject()
                        .put("status", commandStatus)
                        .put("error_message", errorMessage)
                        .toString()
                        .toByteArray())
                }
                if (connection.responseCode !in 200..299) {
                    throw IOException("HTTP ${connection.responseCode}")
                }
                connection.disconnect()
            } catch (error: Exception) {
                Log.w("OrbitQuest", "Stav kioskového příkazu se nepodařilo uložit.", error)
            }
        }
    }

    private fun enterKioskMode() {
        val wasLocked = preferences.getBoolean(LOCKED, false)
        val appsAlreadyHandled = preferences.contains(LOCKED_APP_PACKAGES)
        getSystemService(DevicePolicyManager::class.java).setLockTaskPackages(
            ComponentName(this, OrbitDeviceAdminReceiver::class.java),
            arrayOf(packageName),
        )
        if (getSystemService(ActivityManager::class.java).lockTaskModeState == ActivityManager.LOCK_TASK_MODE_NONE) {
            startLockTask()
        }
        preferences.edit().putBoolean(LOCKED, true).apply()
        setKioskMode(true)
        if (!wasLocked || !appsAlreadyHandled) suspendUserApps()
    }

    private fun exitKioskMode() {
        val suspendedPackages = preferences.getStringSet(LOCKED_APP_PACKAGES, emptySet()).orEmpty()
        if (suspendedPackages.isNotEmpty()) {
            val failedPackages = getSystemService(DevicePolicyManager::class.java).setPackagesSuspended(
                ComponentName(this, OrbitDeviceAdminReceiver::class.java),
                suspendedPackages.toTypedArray(),
                false,
            )
            preferences.edit().putStringSet(LOCKED_APP_PACKAGES, failedPackages.toSet()).apply()
            if (failedPackages.isNotEmpty()) {
                throw IllegalStateException("Nepodařilo se obnovit aplikace: ${failedPackages.joinToString()}")
            }
        }
        preferences.edit().remove(LOCKED_APP_PACKAGES).apply()
        stopLockTask()
        preferences.edit().putBoolean(LOCKED, false).apply()
        setKioskMode(false)
    }

    private fun suspendUserApps() {
        val admin = ComponentName(this, OrbitDeviceAdminReceiver::class.java)
        val packageNames = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
            .asSequence()
            .filter { it.packageName != packageName && it.flags and ApplicationInfo.FLAG_SYSTEM == 0 }
            .map { it.packageName }
            .filterNot(packageManager::isPackageSuspended)
            .toSet()
        preferences.edit().putStringSet(LOCKED_APP_PACKAGES, packageNames).apply()
        if (packageNames.isEmpty()) return

        val failedPackages = getSystemService(DevicePolicyManager::class.java).setPackagesSuspended(
            admin,
            packageNames.toTypedArray(),
            true,
        )
        val suspendedPackages = packageNames - failedPackages.toSet()
        preferences.edit().putStringSet(LOCKED_APP_PACKAGES, suspendedPackages).apply()
        if (failedPackages.isNotEmpty()) {
            throw IllegalStateException("Nepodařilo se zavřít aplikace: ${failedPackages.joinToString()}")
        }
    }

    private fun json(value: String) = JSONObject.quote(value)

    private abstract class SdpObserver : org.webrtc.SdpObserver {
        override fun onCreateFailure(error: String) {
            Log.w("OrbitQuest", "WebRTC SDP nabídka selhala: $error")
        }
        override fun onSetFailure(error: String) {
            Log.w("OrbitQuest", "WebRTC SDP nastavení selhalo: $error")
        }
        override fun onCreateSuccess(description: SessionDescription) {}
        override fun onSetSuccess() {}
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 12f
        setTextColor(0xff218c83.toInt())
    }

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        textSize = 30f
        setTextColor(0xff17202b.toInt())
        setPadding(0, 8, 0, 8)
    }

    private fun description(text: String) = TextView(this).apply {
        this.text = text
        textSize = 16f
        setTextColor(0xff6b7785.toInt())
    }

    private fun input(hint: String, value: String) = EditText(this).apply {
        this.hint = hint
        setText(value)
        textSize = 16f
        setSingleLine(true)
        setPadding(0, 20, 0, 8)
    }

    private fun startBackgroundScreenCaptureService(
        permissionData: Intent,
        offer: SessionDescription?,
        remoteCandidates: List<org.webrtc.IceCandidate>,
    ) {
        val candidates = org.json.JSONArray().apply {
            remoteCandidates.forEach { candidate ->
                put(JSONObject()
                    .put("sdpMid", candidate.sdpMid)
                    .put("sdpMLineIndex", candidate.sdpMLineIndex)
                    .put("candidate", candidate.sdp))
            }
        }
        val serviceIntent = Intent(this, ScreenCaptureForegroundService::class.java)
            .putExtra(ScreenCaptureForegroundService.EXTRA_PERMISSION_DATA, permissionData)
            .putExtra(ScreenCaptureForegroundService.EXTRA_REMOTE_CANDIDATES, candidates.toString())
        if (offer != null) serviceIntent.putExtra(ScreenCaptureForegroundService.EXTRA_OFFER_SDP, offer.description)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(serviceIntent)
            else startService(serviceIntent)
            ScreenCaptureForegroundService.setScreenCapturePermissionActive(true)
        } catch (error: SecurityException) {
            ScreenCaptureForegroundService.setScreenCapturePermissionActive(false)
            Log.e("OrbitQuest", "Background WebRTC službu se nepodařilo spustit.", error)
        }
    }
}
