package com.qunking.qunview

import android.content.Context
import android.content.Intent
import android.Manifest
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioPlaybackCaptureConfiguration
import android.os.Build
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.DataChannel
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors

/** Sender-side WebRTC pipeline with one independent peer connection per approved viewer. */
class WebRtcScreenStreamer(
    private val context: Context,
    private val projectionPermission: Intent,
    private val allowRemoteAssistance: Boolean,
    private val allowMicrophone: Boolean,
    private val onSessionReady: (String) -> Unit,
    private val onError: (String) -> Unit,
    private val onViewerRequest: (String) -> Unit,
    private val onViewerLeft: (String) -> Unit,
    private val onStopped: () -> Unit
) {
    companion object {
        private const val TAG = "QunViewWebRTC"
        private const val SIGNALING_URL = "wss://qunview-signaling.onrender.com"
        private const val VIEWER_BASE_URL = "https://qunview-viewer.onrender.com"
    }

    private data class ViewerConnection(
        val peer: PeerConnection,
        var controlChannel: DataChannel? = null,
        var internalAudioChannel: DataChannel? = null,
        val pendingRemoteIce: MutableList<IceCandidate> = mutableListOf(),
        @Volatile var approved: Boolean = true,
        @Volatile var remoteControlApproved: Boolean = false,
        @Volatile var remoteControlRequestPending: Boolean = false,
        @Volatile var approvedAccessibilityService: QunViewAccessibilityService? = null,
        @Volatile var recoveryPending: Boolean = false
    )

    private val client = OkHttpClient.Builder().pingInterval(20, TimeUnit.SECONDS).build()
    @Volatile private var stopped = false
    private var socket: WebSocket? = null
    private var factory: PeerConnectionFactory? = null
    private var capturer: ScreenCapturerAndroid? = null
    private var videoSource: VideoSource? = null
    private var videoTrack: VideoTrack? = null
    private var recordingController: ScreenRecordingController? = null
    private var microphoneSource: org.webrtc.AudioSource? = null
    private var microphoneTrack: org.webrtc.AudioTrack? = null
    @Volatile private var playbackCaptureRunning = false
    @Volatile private var playbackAudioRecord: AudioRecord? = null
    private var playbackAudioThread: Thread? = null
    private var egl: EglBase? = null
    private var textureHelper: SurfaceTextureHelper? = null
    private var sessionId: String? = null
    private var resumeToken: String? = null
    private var viewerToken: String? = null
    // The owner proof authenticates persistent session creation over WSS.
    // It stays in private app storage and is never placed in the viewer invite URL.
    // The public owner ID is a truncated SHA-256 digest of that private proof.
    private val ownerSecret = getOrCreateIdentityToken("owner_secret", 32)
    private val ownerId = MessageDigest.getInstance("SHA-256")
        .digest(ownerSecret.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        .take(16)
        .joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    private val persistentViewerToken = getOrCreateIdentityToken("viewer_token", 32)
    private var retryDelay = 2L
    private var retryPending = false
    private val retryExecutor = Executors.newSingleThreadScheduledExecutor()
    private val viewers = ConcurrentHashMap<String, ViewerConnection>()
    private val pendingViewerIds = ConcurrentHashMap.newKeySet<String>()

    fun start() {
        if (stopped) return
        initializeWebRtc()
        connectSignaling()
    }

    @Synchronized private fun connectSignaling() {
        if (stopped || socket != null) return
        val newSocket = client.newWebSocket(Request.Builder().url(SIGNALING_URL).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (stopped) { webSocket.close(1000, "Sender stopped"); return }
                val id = sessionId
                val token = resumeToken
                val payload = if (id != null && token != null)
                    JSONObject().put("type", "resume-session").put("sessionId", id).put("resumeToken", token)
                else createSessionMessage()
                webSocket.send(payload.toString())
            }
            override fun onMessage(webSocket: WebSocket, text: String) { if (!stopped) handleSignal(text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Log.w(TAG, "Signaling interrupted; retrying", t)
                synchronized(this@WebRtcScreenStreamer) { if (socket === webSocket) socket = null }
                scheduleReconnect()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(this@WebRtcScreenStreamer) { if (socket === webSocket) socket = null }
                if (!stopped) scheduleReconnect()
            }
        })
        socket = newSocket
    }

    @Synchronized private fun scheduleReconnect() {
        if (stopped || retryPending) return
        retryPending = true
        closeAllPeers()
        retryExecutor.schedule({
            synchronized(this@WebRtcScreenStreamer) {
                retryPending = false
                if (!stopped) connectSignaling()
            }
        }, retryDelay, TimeUnit.SECONDS)
        retryDelay = (retryDelay * 2).coerceAtMost(30L)
    }

    private fun schedulePeerRecovery(viewerId: String, state: PeerConnection.IceConnectionState) {
        val connection = viewers[viewerId] ?: return
        if (stopped || connection.recoveryPending) return
        connection.recoveryPending = true
        retryExecutor.schedule({
            synchronized(this@WebRtcScreenStreamer) {
                connection.recoveryPending = false
                if (stopped || viewers[viewerId] !== connection) return@synchronized
                val currentState = connection.peer.iceConnectionState()
                if (currentState != PeerConnection.IceConnectionState.DISCONNECTED &&
                    currentState != PeerConnection.IceConnectionState.FAILED) return@synchronized
                Log.w(TAG, "Viewer $viewerId WebRTC ICE $state persisted; rebuilding peer")
                closeViewer(viewerId)
                createOffer(viewerId)
            }
        }, if (state == PeerConnection.IceConnectionState.DISCONNECTED) 5L else 0L, TimeUnit.SECONDS)
    }

    private fun initializeWebRtc() {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context)
            .setEnableInternalTracer(false).createInitializationOptions())
        egl = EglBase.create()
        factory = PeerConnectionFactory.builder()
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl!!.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl!!.eglBaseContext))
            .createPeerConnectionFactory()
        videoSource = factory!!.createVideoSource(true)
        capturer = ScreenCapturerAndroid(projectionPermission, object : android.media.projection.MediaProjection.Callback() {
            override fun onStop() { stop() }
        })
        textureHelper = SurfaceTextureHelper.create("QunViewScreenCapture", egl!!.eglBaseContext)
        capturer!!.initialize(textureHelper, context, videoSource!!.capturerObserver)
        capturer!!.startCapture(720, 1280, 15)
        startInternalPlaybackCapture()
        videoTrack = factory!!.createVideoTrack("QunViewScreenTrack", videoSource)
        videoTrack!!.setEnabled(true)
        recordingController = ScreenRecordingController(context)
        videoTrack!!.addSink(recordingController!!)
        if (allowMicrophone && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try {
                microphoneSource = factory!!.createAudioSource(MediaConstraints())
                microphoneTrack = factory!!.createAudioTrack("QunViewMicrophoneTrack", microphoneSource)
                microphoneTrack!!.setEnabled(true)
            } catch (error: Exception) {
                Log.w(TAG, "Optional microphone capture unavailable; screen sharing continues", error)
                microphoneTrack?.dispose()
                microphoneTrack = null
                microphoneSource?.dispose()
                microphoneSource = null
            }
        }
    }

    /**
     * Captures only app playback that Android permits for MediaProjection.
     * PCM is sent over a separate low-latency WebRTC data channel; it is never stored.
     */
    private fun startInternalPlaybackCapture() {
        if (!allowMicrophone ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ||
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val projection = try { capturer?.getMediaProjection() } catch (error: Exception) {
            Log.w(TAG, "MediaProjection is unavailable for playback audio", error)
            null
        } ?: return
        var recorder: AudioRecord? = null
        try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .build()
            val minBuffer = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuffer <= 0) return
            val activeRecorder = AudioRecord.Builder()
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(48_000)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                    .build())
                .setBufferSizeInBytes(maxOf(minBuffer, 48_000 / 5 * 2))
                .setAudioPlaybackCaptureConfig(config)
                .build()
            recorder = activeRecorder
            if (activeRecorder.state != AudioRecord.STATE_INITIALIZED) {
                activeRecorder.release()
                return
            }
            activeRecorder.startRecording()
            playbackAudioRecord = activeRecorder
            playbackCaptureRunning = true
            playbackAudioThread = Thread({
                val samples = ShortArray(960)
                while (playbackCaptureRunning && !stopped) {
                    val count = try {
                        activeRecorder.read(samples, 0, samples.size, AudioRecord.READ_BLOCKING)
                    } catch (error: Exception) {
                        Log.w(TAG, "Internal playback audio read stopped", error)
                        break
                    }
                    if (count <= 0) continue
                    val packet = ByteBuffer.allocate(count * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    for (index in 0 until count) packet.putShort(samples[index])
                    packet.flip()
                    viewers.values.forEach { viewer ->
                        val channel = viewer.internalAudioChannel
                        if (channel != null && channel.state() == DataChannel.State.OPEN &&
                            channel.bufferedAmount() < 96L * 1024L) {
                            try { channel.send(DataChannel.Buffer(packet.asReadOnlyBuffer(), true)) }
                            catch (error: Exception) { Log.w(TAG, "Could not forward an internal audio frame", error) }
                        }
                    }
                }
            }, "QunViewPlaybackAudio").apply { isDaemon = true; start() }
        } catch (error: Exception) {
            Log.w(TAG, "Internal app audio is unavailable; screen and microphone sharing continue", error)
            playbackCaptureRunning = false
            playbackAudioRecord = null
            try { recorder?.stop() } catch (_: Exception) {}
            recorder?.release()
        }
    }

    private fun stopInternalPlaybackCapture() {
        playbackCaptureRunning = false
        val recorder = playbackAudioRecord
        playbackAudioRecord = null
        try { recorder?.stop() } catch (_: Exception) {}
        try { recorder?.release() } catch (_: Exception) {}
        playbackAudioThread?.interrupt()
        playbackAudioThread = null
    }

    private fun fetchIceServers(): List<PeerConnection.IceServer> =
        listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())

    private fun createPeer(viewerId: String): ViewerConnection? {
        if (stopped) return null
        viewers[viewerId]?.let { return it }
        lateinit var connection: ViewerConnection
        val peer = factory!!.createPeerConnection(PeerConnection.RTCConfiguration(fetchIceServers()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
                when (state) {
                    PeerConnection.IceConnectionState.DISCONNECTED,
                    PeerConnection.IceConnectionState.FAILED -> schedulePeerRecovery(viewerId, state)
                    else -> {}
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) {}
            override fun onIceCandidate(candidate: IceCandidate) {
                sendSignal(JSONObject().put("type", "ice-candidate").put("viewerId", viewerId).put("data", JSONObject()
                    .put("sdpMid", candidate.sdpMid).put("sdpMLineIndex", candidate.sdpMLineIndex).put("candidate", candidate.sdp)))
            }
            override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) {}
            override fun onAddStream(stream: org.webrtc.MediaStream) {}
            override fun onRemoveStream(stream: org.webrtc.MediaStream) {}
            override fun onDataChannel(channel: DataChannel) {}
            override fun onRenegotiationNeeded() {}
            override fun onAddTrack(receiver: org.webrtc.RtpReceiver, streams: Array<out org.webrtc.MediaStream>) {}
        }) ?: run {
            onError("Could not create a connection for one viewer.")
            return null
        }
        connection = ViewerConnection(peer)
        viewers[viewerId] = connection
        peer.addTrack(videoTrack, listOf("QunViewScreenStream"))
        microphoneTrack?.let { peer.addTrack(it, listOf("QunViewMicrophoneStream")) }
        if (playbackAudioRecord != null) {
            val audioInit = DataChannel.Init().apply { ordered = false; maxRetransmits = 0 }
            connection.internalAudioChannel = peer.createDataChannel("qunview-internal-audio", audioInit)
        }
        val observedControlChannel = peer.createDataChannel("qunview-control", DataChannel.Init())
        connection.controlChannel = observedControlChannel
        observedControlChannel.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                if (viewers[viewerId] !== connection) return
                when (observedControlChannel.state()) {
                    DataChannel.State.OPEN -> {
                        // The owner's one-time Accessibility consent and this viewer's
                        // Allow decision are sufficient; do not require another prompt.
                        val accessibilityService = QunViewAccessibilityService.instance
                        if (RemoteAssistancePolicy.canRequestControl(
                                allowRemoteAssistance, connection.approved, accessibilityService != null)) {
                            connection.approvedAccessibilityService = accessibilityService
                            connection.remoteControlApproved = true
                            accessibilityService?.authorizeRemoteCommandsForViewer(viewerId)
                            AuditHistory.record(context, "REMOTE_CONTROL_APPROVED", "Viewer " + viewerId.take(8))
                            sendControlReply(connection, "control-approved")
                        }
                    }
                    DataChannel.State.CLOSED, DataChannel.State.CLOSING ->
                        revokeRemoteControlApproval(connection, viewerId)
                    else -> {}
                }
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                if (!buffer.binary && buffer.data.remaining() <= 1024 && viewers[viewerId] === connection) {
                    try {
                        val bytes = ByteArray(buffer.data.remaining())
                        buffer.data.get(bytes)
                        val command = JSONObject(String(bytes, Charsets.UTF_8))
                        when (command.optString("action")) {
                            "request-control" -> {
                                AuditHistory.record(context, "REMOTE_CONTROL_REQUESTED", "Viewer " + viewerId.take(8))
                                val accessibilityService = QunViewAccessibilityService.instance
                                if (RemoteAssistancePolicy.canRequestControl(allowRemoteAssistance, connection.approved, accessibilityService != null)) {
                                    connection.remoteControlRequestPending = false
                                    connection.approvedAccessibilityService = accessibilityService
                                    connection.remoteControlApproved = true
                                    accessibilityService?.authorizeRemoteCommandsForViewer(viewerId)
                                    AuditHistory.record(context, "REMOTE_CONTROL_APPROVED", "Viewer " + viewerId.take(8))
                                    sendControlReply(connection, "control-approved")
                                } else {
                                    AuditHistory.record(context, "REMOTE_CONTROL_DENIED", "Viewer " + viewerId.take(8))
                                    revokeRemoteControlApproval(connection, viewerId)
                                    sendControlReply(connection, "control-denied")
                                }
                            }
                            "release-control" -> {
                                AuditHistory.record(context, "REMOTE_CONTROL_RELEASED", "Viewer " + viewerId.take(8))
                                revokeRemoteControlApproval(connection, viewerId)
                                QunViewAccessibilityService.instance?.revokeRemoteCommandsForViewer(viewerId)
                            }
                            "back", "home", "tap", "swipe" -> {
                                AuditHistory.record(context, "REMOTE_ACTION", command.optString("action") + " by viewer " + viewerId.take(8))
                                val accessibilityService = QunViewAccessibilityService.instance
                                if (RemoteAssistancePolicy.canExecuteControl(allowRemoteAssistance, connection.approved,
                                        connection.remoteControlApproved, accessibilityService != null) &&
                                    accessibilityService != null && connection.approvedAccessibilityService === accessibilityService) {
                                    accessibilityService.performRemoteCommand(viewerId, command)
                                } else if (connection.remoteControlApproved) {
                                    revokeRemoteControlApproval(connection, viewerId)
                                }
                            }
                        }
                    } catch (error: Exception) { Log.w(TAG, "Rejected control message from $viewerId", error) }
                }
            }
        })
        return connection
    }

    @Synchronized fun startLocalRecording(): Boolean = recordingController?.start() ?: false

    @Synchronized fun stopLocalRecording() { recordingController?.stop() }

    @Synchronized fun approveViewer(viewerId: String) {
        if (stopped || viewerId !in pendingViewerIds) return
        pendingViewerIds.remove(viewerId)
        sendSignal(JSONObject().put("type", "approve-viewer").put("viewerId", viewerId))
    }

    @Synchronized fun denyViewer(viewerId: String) {
        if (stopped || viewerId !in pendingViewerIds) return
        pendingViewerIds.remove(viewerId)
        sendSignal(JSONObject().put("type", "deny-viewer").put("viewerId", viewerId))
    }

    private fun revokeRemoteControlApproval(connection: ViewerConnection, viewerId: String) {
        connection.remoteControlApproved = false
        connection.remoteControlRequestPending = false
        connection.approvedAccessibilityService = null
        QunViewAccessibilityService.instance?.revokeRemoteCommandsForViewer(viewerId)
    }

    @Synchronized fun denyRemoteControl() {
        QunViewAccessibilityService.instance?.clearPendingRemoteCommands()
        viewers.forEach { (viewerId, connection) ->
            revokeRemoteControlApproval(connection, viewerId)
            sendControlReply(connection, "control-denied")
        }
    }

    private fun sendControlReply(connection: ViewerConnection, action: String) {
        val bytes = ByteBuffer.wrap(JSONObject().put("action", action).toString().toByteArray(Charsets.UTF_8))
        connection.controlChannel?.send(DataChannel.Buffer(bytes, false))
    }

    private fun createOffer(viewerId: String) {
        val connection = createPeer(viewerId) ?: return
        if (!connection.approved) return
        connection.peer.createOffer(object : SdpObserver {
            override fun onCreateSuccess(description: SessionDescription) {
                if (viewers[viewerId] !== connection) return
                connection.peer.setLocalDescription(object : SdpObserver {
                    override fun onSetSuccess() {
                        sendSignal(JSONObject().put("type", "offer").put("viewerId", viewerId).put("data", JSONObject()
                            .put("type", description.type.canonicalForm()).put("sdp", description.description)))
                    }
                    override fun onSetFailure(error: String) { onError("Could not set local video description for a viewer.") }
                    override fun onCreateSuccess(description: SessionDescription) {}
                    override fun onCreateFailure(error: String) {}
                }, description)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String) { onError("Could not create a viewer video connection.") }
            override fun onSetFailure(error: String) {}
        }, MediaConstraints())
    }

    private fun closeViewer(viewerId: String) {
        val connection = viewers.remove(viewerId) ?: return
        revokeRemoteControlApproval(connection, viewerId)
        QunViewAccessibilityService.instance?.revokeRemoteCommandsForViewer(viewerId)
        connection.controlChannel?.unregisterObserver()
        connection.controlChannel?.close()
        connection.controlChannel?.dispose()
        connection.internalAudioChannel?.close()
        connection.internalAudioChannel?.dispose()
        connection.peer.close()
        connection.peer.dispose()
    }

    private fun closeAllPeers() {
        viewers.keys.toList().forEach { closeViewer(it) }
    }

    private fun handleSignal(raw: String) {
        try {
            val message = JSONObject(raw)
            val viewerId = message.optString("viewerId")
            when (message.optString("type")) {
                "session-created" -> {
                    sessionId = message.getString("sessionId")
                    resumeToken = message.getString("resumeToken")
                    viewerToken = message.getString("viewerToken")
                    retryDelay = 2L
                    retryPending = false
                    onSessionReady("$VIEWER_BASE_URL/?owner=$ownerId&key=$viewerToken")
                }
                "session-resumed" -> {
                    retryDelay = 2L
                    retryPending = false
                }
                "viewer-join-request" -> {
                    if (viewerId.isNotBlank() && pendingViewerIds.add(viewerId)) onViewerRequest(viewerId)
                }
                "viewer-approved" -> {
                    pendingViewerIds.remove(viewerId)
                    val connection = viewers[viewerId]
                    if (connection != null) connection.approved = true
                    createOffer(viewerId)
                }
                "viewer-denied-by-sender" -> {
                    pendingViewerIds.remove(viewerId)
                    closeViewer(viewerId)
                    onViewerLeft(viewerId)
                }
                "viewer-left" -> {
                    AuditHistory.record(context, "VIEWER_LEFT", "Viewer " + viewerId.take(8))
                    pendingViewerIds.remove(viewerId)
                    closeViewer(viewerId)
                    onViewerLeft(viewerId)
                }
                "sender-reconnected" -> {
                    val connection = viewers[viewerId]
                    if (connection != null) {
                        connection.approved = true
                        createOffer(viewerId)
                    } else createOffer(viewerId)
                }
                "answer" -> {
                    val connection = viewers[viewerId] ?: return
                    val data = message.getJSONObject("data")
                    val description = SessionDescription(SessionDescription.Type.fromCanonicalForm(data.getString("type")), data.getString("sdp"))
                    connection.peer.setRemoteDescription(object : SdpObserver {
                        override fun onSetSuccess() {
                            synchronized(connection.pendingRemoteIce) {
                                connection.pendingRemoteIce.forEach { connection.peer.addIceCandidate(it) }
                                connection.pendingRemoteIce.clear()
                            }
                        }
                        override fun onSetFailure(error: String) { onError("A viewer answer was rejected.") }
                        override fun onCreateSuccess(description: SessionDescription) {}
                        override fun onCreateFailure(error: String) {}
                    }, description)
                }
                "ice-candidate" -> {
                    val connection = viewers[viewerId] ?: return
                    val data = message.getJSONObject("data")
                    val candidate = IceCandidate(data.optString("sdpMid"), data.optInt("sdpMLineIndex"), data.getString("candidate"))
                    if (connection.peer.remoteDescription == null) {
                        synchronized(connection.pendingRemoteIce) { connection.pendingRemoteIce.add(candidate) }
                    } else connection.peer.addIceCandidate(candidate)
                }
                "error" -> {
                    val msg = message.optString("message", "Signaling error.")
                    if (msg == "Session cannot be resumed" && socket != null) {
                        sessionId = null
                        resumeToken = null
                        viewerToken = persistentViewerToken
                        closeAllPeers()
                        pendingViewerIds.clear()
                        socket?.send(createSessionMessage().toString())
                    } else onError(msg)
                }
            }
        } catch (error: Exception) {
            Log.e(TAG, "Invalid signaling message", error)
            onError("Received an invalid connection message.")
        }
    }

    private fun createSessionMessage(): JSONObject =
        JSONObject().put("type", "create-session")
            .put("ownerId", ownerId)
            .put("ownerSecret", ownerSecret)
            .put("viewerToken", persistentViewerToken)

    private fun getOrCreateIdentityToken(key: String, byteCount: Int): String {
        val preferences = context.getSharedPreferences("qunview_identity", Context.MODE_PRIVATE)
        val existing = preferences.getString(key, null)
        if (existing != null && existing.matches(Regex("^[a-f0-9]{${byteCount * 2}}$"))) return existing
        val bytes = ByteArray(byteCount)
        SecureRandom().nextBytes(bytes)
        val token = bytes.joinToString("") { "%02x".format(it) }
        check(preferences.edit().putString(key, token).commit()) { "Unable to save QunView device identity" }
        return token
    }

    private fun sendSignal(message: JSONObject) { if (!stopped) socket?.send(message.toString()) }

    @Synchronized fun stop() {
        if (stopped) return
        stopped = true
        socket?.send(JSONObject().put("type", "end-session").toString())
        socket?.close(1000, "Sender stopped")
        socket = null
        retryExecutor.shutdownNow()
        QunViewAccessibilityService.instance?.clearPendingRemoteCommands()
        closeAllPeers()
        pendingViewerIds.clear()
        stopInternalPlaybackCapture()
        try { capturer?.stopCapture() } catch (error: Exception) { Log.w(TAG, "Capture already stopped", error) }
        capturer?.dispose(); capturer = null
        microphoneTrack?.dispose(); microphoneTrack = null
        microphoneSource?.dispose(); microphoneSource = null
        recordingController?.stop()
        recordingController?.let { videoTrack?.removeSink(it) }
        recordingController = null
        videoTrack?.dispose(); videoTrack = null
        videoSource?.dispose(); videoSource = null
        textureHelper?.dispose(); textureHelper = null
        factory?.dispose(); factory = null
        egl?.release(); egl = null
        client.dispatcher.executorService.shutdown()
        onStopped()
    }
}
