package com.oshinobu.app.call

import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjection
import android.os.Build
import android.view.WindowManager
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.oshinobu.core.service.IceServer
import com.oshinobu.core.service.Logger
import com.oshinobu.core.service.RtcEngine
import com.oshinobu.core.service.RtcEvents
import com.oshinobu.core.service.RtcSession
import com.oshinobu.core.service.SignalingState
import com.oshinobu.core.service.VideoInput
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.AddIceObserver
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.IceCandidateErrorEvent
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.ScreenCapturerAndroid
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * WebRTC на Android (org.webrtc, сборка webrtc-sdk).
 * Одна фабрика на процесс; видео — дорожки для экрана звонка
 * ([localVideo]/[remoteVideo]) и общий EGL-контекст для их отрисовки.
 *
 * Журнал — всё, что нужно, чтобы понять, почему звонок не соединился:
 * этапы соединения, типы найденных ICE-кандидатов и выбранная пара (без
 * IP-адресов), ошибки TURN/STUN, ошибки микрофона и динамика (ошибкой —
 * с отправкой журнала).
 */
class WebRtcEngine(private val context: Context, private val log: Logger) : RtcEngine {
    val egl: EglBase by lazy { EglBase.create() }

    private val factory: PeerConnectionFactory by lazy {
        val started = System.currentTimeMillis()
        log.log("WebRTC factory init")
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        val audio = JavaAudioDeviceModule.builder(context)
            .setUseHardwareAcousticEchoCanceler(true)
            .setUseHardwareNoiseSuppressor(true)
            .setAudioRecordErrorCallback(object : JavaAudioDeviceModule.AudioRecordErrorCallback {
                override fun onWebRtcAudioRecordInitError(message: String?) = log.error("WebRTC mic init error: $message")
                override fun onWebRtcAudioRecordStartError(code: JavaAudioDeviceModule.AudioRecordStartErrorCode?, message: String?) =
                    log.error("WebRTC mic start error $code: $message")
                override fun onWebRtcAudioRecordError(message: String?) = log.error("WebRTC mic error: $message")
            })
            .setAudioTrackErrorCallback(object : JavaAudioDeviceModule.AudioTrackErrorCallback {
                override fun onWebRtcAudioTrackInitError(message: String?) = log.error("WebRTC speaker init error: $message")
                override fun onWebRtcAudioTrackStartError(code: JavaAudioDeviceModule.AudioTrackStartErrorCode?, message: String?) =
                    log.error("WebRTC speaker start error $code: $message")
                override fun onWebRtcAudioTrackError(message: String?) = log.error("WebRTC speaker error: $message")
            })
            .setAudioRecordStateCallback(object : JavaAudioDeviceModule.AudioRecordStateCallback {
                override fun onWebRtcAudioRecordStart() = log.log("WebRTC mic started")
                override fun onWebRtcAudioRecordStop() = log.log("WebRTC mic stopped")
            })
            .setAudioTrackStateCallback(object : JavaAudioDeviceModule.AudioTrackStateCallback {
                override fun onWebRtcAudioTrackStart() = log.log("WebRTC speaker started")
                override fun onWebRtcAudioTrackStop() = log.log("WebRTC speaker stopped")
            })
            .createAudioDeviceModule()
        PeerConnectionFactory.builder()
            .setAudioDeviceModule(audio)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(egl.eglBaseContext, true, true))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(egl.eglBaseContext))
            .createPeerConnectionFactory()
            .also { log.log("WebRTC factory ready in ${System.currentTimeMillis() - started}ms") }
    }

    private val _localVideo = MutableStateFlow<VideoTrack?>(null)
    private val _remoteVideo = MutableStateFlow<VideoTrack?>(null)

    /** Своя камера (когда включена). */
    val localVideo: StateFlow<VideoTrack?> = _localVideo.asStateFlow()

    /** Видео собеседника (дорожка есть, даже если он её выключил — смотреть на флаг звонка). */
    val remoteVideo: StateFlow<VideoTrack?> = _remoteVideo.asStateFlow()

    override fun createSession(iceServers: List<IceServer>, events: RtcEvents): RtcSession = Session(iceServers, events)

    /**
     * Согласие на показ экрана (результат системного диалога MediaProjection) — для следующего
     * включения показа экрана. Одноразовое: Android 14+ не даёт использовать его дважды.
     */
    @Volatile var screenCaptureGrant: Intent? = null

    private val main = Handler(Looper.getMainLooper())

    private companion object {
        const val CAPTURE_WIDTH = 1280
        const val CAPTURE_HEIGHT = 720
        const val CAPTURE_FPS = 30

        /** Показ экрана: текст и интерфейс — чёткость важнее плавности. */
        const val SCREEN_FPS = 15
        const val SCREEN_MAX_SIDE = 1280
    }

    private inner class Session(iceServers: List<IceServer>, private val events: RtcEvents) : RtcSession, PeerConnection.Observer {
        private val pc: PeerConnection = factory.createPeerConnection(
            PeerConnection.RTCConfiguration(
                iceServers.map { s ->
                    PeerConnection.IceServer.builder(s.urls).apply {
                        s.username?.let(::setUsername)
                        s.credential?.let(::setPassword)
                    }.createIceServer()
                },
            ).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                // новая сеть посреди разговора (Wi-Fi ↔ мобильная) — сразу свои кандидаты собеседнику,
                // как на iOS; без этого кандидаты собирались один раз и путь через новую сеть не искался
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
            },
            this,
        ) ?: error("WebRTC: не удалось создать соединение")

        init {
            log.log("WebRTC peer connection created, ice servers: ${iceServers.joinToString { s -> s.urls.joinToString("|") { it.substringBefore('?') } }}")
        }

        private var audioSource: AudioSource? = null
        private var audioTrack: AudioTrack? = null
        private var videoSource: VideoSource? = null
        private var videoTrack: VideoTrack? = null
        private var capturer: CameraVideoCapturer? = null
        private var captureHelper: SurfaceTextureHelper? = null
        @Volatile private var capturing = false
        @Volatile private var closed = false
        private var cameraFront = true

        /** Своё видео собеседнику — одна строка: камера и экран сменяют друг друга в ней без renegotiation. */
        private var videoSender: RtpSender? = null

        // показ экрана: источник и дорожка — на весь звонок, захват — новый на каждый показ
        private var screenSource: VideoSource? = null
        private var screenTrack: VideoTrack? = null
        private var screenCapturer: ScreenCapturerAndroid? = null
        private var screenHelper: SurfaceTextureHelper? = null
        @Volatile private var sharing = false

        /**
         * Камеру отобрала система: у свёрнутого приложения Android её отключает,
         * WebRTC при этом сам останавливает захват. Флаг видео остаётся включённым,
         * и у собеседника замирала картинка, пока звонок не кончится
         * («camera is not running» при смене камеры, Samsung A14, +75).
         */
        @Volatile private var cameraLost = false

        private val cameraEvents = object : CameraVideoCapturer.CameraEventsHandler {
            override fun onCameraError(error: String?) {
                cameraLost = true
                log.error("WebRTC camera error: $error")
            }

            override fun onCameraDisconnected() {
                cameraLost = true
                log.log("WebRTC camera disconnected (taken by the system or another app)")
            }

            override fun onCameraFreezed(error: String?) = log.log("WebRTC camera frozen: $error")
            override fun onCameraOpening(cameraName: String?) = log.log("WebRTC camera opening")
            override fun onFirstFrameAvailable() = log.log("WebRTC camera first frame")
            override fun onCameraClosed() = log.log("WebRTC camera closed")
        }

        /** Приложение снова на экране — камеру можно вернуть. */
        private val foregroundObserver = object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                if (closed || !capturing || !cameraLost) return
                cameraLost = false
                log.log("WebRTC camera restarted after returning to foreground")
                capturer?.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)
            }
        }

        override val signalingState: SignalingState
            get() = when (pc.signalingState()) {
                PeerConnection.SignalingState.STABLE -> SignalingState.STABLE
                PeerConnection.SignalingState.HAVE_LOCAL_OFFER -> SignalingState.HAVE_LOCAL_OFFER
                else -> SignalingState.OTHER
            }

        private suspend fun create(offer: Boolean): String {
            val sdp = suspendCancellableCoroutine { cont ->
                val observer = object : SdpObserver {
                    override fun onCreateSuccess(desc: SessionDescription) = cont.resume(desc)
                    override fun onCreateFailure(error: String?) = cont.resumeWithException(IllegalStateException("createSdp: $error"))
                    override fun onSetSuccess() = Unit
                    override fun onSetFailure(error: String?) = Unit
                }
                if (offer) pc.createOffer(observer, MediaConstraints()) else pc.createAnswer(observer, MediaConstraints())
            }
            setDescription(local = true, sdp)
            return sdp.description
        }

        private suspend fun setDescription(local: Boolean, desc: SessionDescription) = suspendCancellableCoroutine { cont ->
            val observer = object : SdpObserver {
                override fun onCreateSuccess(desc: SessionDescription) = Unit
                override fun onCreateFailure(error: String?) = Unit
                override fun onSetSuccess() = cont.resume(Unit)
                override fun onSetFailure(error: String?) = cont.resumeWithException(IllegalStateException("setDescription: $error"))
            }
            if (local) pc.setLocalDescription(observer, desc) else pc.setRemoteDescription(observer, desc)
        }

        override suspend fun createOffer(): String = create(offer = true)

        override suspend fun createAnswer(): String = create(offer = false)

        override suspend fun setRemoteDescription(type: String, sdp: String) =
            setDescription(local = false, SessionDescription(SessionDescription.Type.fromCanonicalForm(type), sdp))

        override suspend fun rollback() = setDescription(local = true, SessionDescription(SessionDescription.Type.ROLLBACK, ""))

        override suspend fun addIceCandidate(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
            log.log("WebRTC remote candidate ${describeCandidate(candidate)}")
            pc.addIceCandidate(
                IceCandidate(sdpMid ?: "", sdpMLineIndex, candidate),
                object : AddIceObserver {
                    override fun onAddSuccess() = Unit
                    override fun onAddFailure(error: String?) = log.log("WebRTC remote candidate rejected: $error")
                },
            )
        }

        override suspend fun startAudio(micEnabled: Boolean) {
            val source = factory.createAudioSource(MediaConstraints())
            val track = factory.createAudioTrack("audio0", source)
            track.setEnabled(micEnabled)
            pc.addTrack(track, listOf("stream0"))
            audioSource = source
            audioTrack = track
        }

        override fun setMicEnabled(enabled: Boolean) {
            audioTrack?.setEnabled(enabled)
        }

        override suspend fun setVideoInput(input: VideoInput?): VideoInput? {
            if (closed) return null
            return when (input) {
                null -> {
                    stopCamera()
                    stopScreen()
                    null
                }
                VideoInput.SCREEN -> {
                    // сначала экран: не дали разрешения — камера остаётся как была
                    val track = startScreen()
                    stopCamera()
                    send(track)
                    VideoInput.SCREEN
                }
                VideoInput.FRONT_CAMERA, VideoInput.BACK_CAMERA -> {
                    val front = startCamera(input == VideoInput.FRONT_CAMERA)
                    stopScreen()
                    send(checkNotNull(videoTrack))
                    if (front) VideoInput.FRONT_CAMERA else VideoInput.BACK_CAMERA
                }
            }
        }

        /** [track] — в строку своего видео; первый раз за звонок — новая строка (→ renegotiation). */
        private fun send(track: VideoTrack) {
            val sender = videoSender
            if (sender == null) {
                // своё видео — всегда новой строкой (addTransceiver), а не addTrack: тот по стандарту
                // переиспользует видеостроку собеседника, если видео первым включил он, и меняет
                // её направление — Linux-клиент (GStreamer 1.20) смену направления не поддерживает,
                // и наше видео до него не доходило
                videoSender = pc.addTransceiver(
                    track,
                    RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV, listOf("stream0")),
                ).sender
            } else if (sender.track()?.id() != track.id()) {
                sender.setTrack(track, false)
            }
        }

        /** Камера ([front] — передняя, если есть); вернёт, передняя ли включилась. */
        private suspend fun startCamera(front: Boolean): Boolean {
            if (videoTrack == null) {
                val enumerator = Camera2Enumerator(context)
                val names = enumerator.deviceNames
                val name = names.firstOrNull { if (front) enumerator.isFrontFacing(it) else enumerator.isBackFacing(it) }
                    ?: names.firstOrNull() ?: error("нет камеры")
                val cam = enumerator.createCapturer(name, cameraEvents)
                val helper = SurfaceTextureHelper.create("CallCapture", egl.eglBaseContext)
                val source = factory.createVideoSource(false)
                cam.initialize(helper, context, source.capturerObserver)
                // возврат камеры при возврате на экран — только звонкам с видео. Не в init:
                // поле наблюдателя объявлено ниже и в конструкторе ещё null — в +76 это роняло
                // каждый звонок (NPE в LifecycleRegistry.addObserver). Добавляется с главного потока.
                main.post { if (!closed) ProcessLifecycleOwner.get().lifecycle.addObserver(foregroundObserver) }
                capturer = cam
                captureHelper = helper
                videoSource = source
                videoTrack = factory.createVideoTrack("video0", source)
                cameraFront = enumerator.isFrontFacing(name)
            }
            val cam = checkNotNull(capturer)
            if (!capturing) {
                cameraLost = false
                cam.startCapture(CAPTURE_WIDTH, CAPTURE_HEIGHT, CAPTURE_FPS)
                capturing = true
            }
            // смена камеры — только у работающей (иначе «camera is not running»)
            if (cameraFront != front) cameraFront = switchCamera()
            videoTrack?.setEnabled(true)
            _localVideo.value = videoTrack
            return cameraFront
        }

        private fun stopCamera() {
            if (capturing && !cameraLost) capturer?.stopCapture()
            capturing = false
            videoTrack?.setEnabled(false)
        }

        /** Захват экрана по согласию из системного диалога ([screenCaptureGrant]). */
        private fun startScreen(): VideoTrack {
            screenTrack?.takeIf { sharing }?.let { return it }
            val grant = checkNotNull(screenCaptureGrant) { "нет согласия на показ экрана" }
            screenCaptureGrant = null
            val source = screenSource ?: factory.createVideoSource(true).also { screenSource = it }
            val capturer = ScreenCapturerAndroid(
                grant,
                object : MediaProjection.Callback() {
                    // остановили не мы (кнопка в шторке, блокировка экрана) — сообщить звонку
                    override fun onStop() {
                        if (closed || !sharing) return
                        log.log("WebRTC screen capture stopped by the system")
                        events.onScreenShareStopped()
                    }
                },
            )
            val helper = SurfaceTextureHelper.create("ScreenCapture", egl.eglBaseContext)
            capturer.initialize(helper, context, source.capturerObserver)
            val (width, height) = screenCaptureSize()
            try {
                capturer.startCapture(width, height, SCREEN_FPS)
            } catch (e: Exception) {
                capturer.dispose()
                helper.dispose()
                throw e
            }
            screenCapturer = capturer
            screenHelper = helper
            sharing = true
            log.log("WebRTC screen capture started ${width}x$height")
            val track = screenTrack ?: factory.createVideoTrack("screen0", source).also { screenTrack = it }
            track.setEnabled(true)
            return track
        }

        private fun stopScreen() {
            if (!sharing) return
            // флаг — до остановки: onStop от неё не должен выглядеть как остановка системой
            sharing = false
            runCatching { screenCapturer?.stopCapture() }
            screenCapturer?.dispose()
            screenHelper?.dispose()
            screenCapturer = null
            screenHelper = null
            screenTrack?.setEnabled(false)
            log.log("WebRTC screen capture stopped")
        }

        /** Размер захвата — пропорции экрана, длинная сторона не больше [SCREEN_MAX_SIDE]. */
        private fun screenCaptureSize(): Pair<Int, Int> {
            val wm = context.getSystemService(WindowManager::class.java)
            val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                wm.maximumWindowMetrics.bounds.let { it.width() to it.height() }
            } else {
                context.resources.displayMetrics.let { it.widthPixels to it.heightPixels }
            }
            val scale = minOf(1f, SCREEN_MAX_SIDE.toFloat() / maxOf(w, h))
            // кодеку нужны чётные стороны
            return ((w * scale).toInt() and 1.inv()) to ((h * scale).toInt() and 1.inv())
        }

        /**
         * Разворот — на первую камеру другой стороны. Не switchCamera() без имени: та берёт
         * следующую по списку, а у телефонов с двумя передними (Pixel 3: обычная и широкая)
         * это снова передняя — картинка только «отдалялась», разворота не было.
         */
        override suspend fun switchCamera(): Boolean {
            val cam = capturer ?: return true
            val enumerator = Camera2Enumerator(context)
            val target = enumerator.deviceNames.firstOrNull { if (cameraFront) enumerator.isBackFacing(it) else enumerator.isFrontFacing(it) }
                ?: return cameraFront
            return suspendCancellableCoroutine<Boolean> { cont ->
                cam.switchCamera(object : CameraVideoCapturer.CameraSwitchHandler {
                    override fun onCameraSwitchDone(isFrontCamera: Boolean) = cont.resume(isFrontCamera)
                    override fun onCameraSwitchError(error: String?) = cont.resumeWithException(IllegalStateException("switchCamera: $error"))
                }, target)
            }.also { cameraFront = it }
        }

        override fun restartIce() {
            if (!closed) pc.restartIce()
        }

        override fun close() {
            if (closed) return
            closed = true
            main.post { ProcessLifecycleOwner.get().lifecycle.removeObserver(foregroundObserver) }
            _localVideo.value = null
            _remoteVideo.value = null
            runCatching { if (capturing && !cameraLost) capturer?.stopCapture() }
            capturer?.dispose()
            captureHelper?.dispose()
            videoSource?.dispose()
            stopScreen()
            screenSource?.dispose()
            audioSource?.dispose()
            pc.dispose()
        }

        // ---- PeerConnection.Observer ----

        override fun onIceCandidate(candidate: IceCandidate) {
            log.log("WebRTC local candidate ${describeCandidate(candidate.sdp)}")
            events.onIceCandidate(candidate.sdp, candidate.sdpMid, candidate.sdpMLineIndex)
        }

        override fun onIceCandidateError(event: IceCandidateErrorEvent) {
            // адрес — свой локальный, в журнал не пишем; url — какой STUN/TURN не ответил
            log.log("WebRTC ICE server error ${event.errorCode} ${event.errorText} at ${event.url.substringBefore('?')}")
        }

        override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent) {
            log.log("WebRTC selected pair local=${describeCandidate(event.local.sdp)} remote=${describeCandidate(event.remote.sdp)}")
        }

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            log.log("WebRTC connection $newState")
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> events.onConnected()
                PeerConnection.PeerConnectionState.FAILED -> events.onFailed()
                else -> Unit
            }
        }

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState) {
            log.log("WebRTC ICE $newState")
            if (newState == PeerConnection.IceConnectionState.CONNECTED || newState == PeerConnection.IceConnectionState.COMPLETED) events.onConnected()
        }

        override fun onRenegotiationNeeded() {
            if (!closed) events.onRenegotiationNeeded()
        }

        override fun onTrack(transceiver: RtpTransceiver) {
            (transceiver.receiver.track() as? VideoTrack)?.let { _remoteVideo.value = it }
        }

        override fun onSignalingChange(newState: PeerConnection.SignalingState) = log.log("WebRTC signaling $newState")
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) = log.log("WebRTC ICE gathering $newState")
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onDataChannel(channel: DataChannel) = Unit
        override fun onAddTrack(receiver: RtpReceiver, streams: Array<out MediaStream>) = Unit
    }
}

/**
 * Кандидат для журнала — только тип (host/srflx/relay), протокол и для
 * relay — транспорт до TURN, без адресов и портов: "relay udp".
 */
private fun describeCandidate(sdp: String): String {
    val parts = sdp.substringAfter("candidate:").split(' ')
    val protocol = parts.getOrNull(2)?.lowercase() ?: "?"
    val type = parts.getOrNull(parts.indexOf("typ") + 1)?.takeIf { parts.contains("typ") } ?: "?"
    return "$type $protocol"
}
