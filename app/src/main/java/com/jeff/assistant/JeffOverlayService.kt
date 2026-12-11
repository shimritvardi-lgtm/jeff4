package com.jeff.assistant

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Base64
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.webkit.CookieManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class JeffOverlayService : Service() {

    private var windowManager: WindowManager? = null
    private var containerView: FrameLayout? = null
    private var orbView: View? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private var webSocket: WebSocket? = null
    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var recordThread: Thread? = null
    private val isRecording = AtomicBoolean(false)
    private val isMuted = AtomicBoolean(false)
    private var tts: TextToSpeech? = null
    private var ttsReady = false

    private var currentPackage = "com.android.launcher"
    private var currentCanSee = false

    override fun onCreate() {
        super.onCreate()
        startOverlayForeground()
        sendBroadcast(Intent(JeffWakeWordService.ACTION_OVERLAY_OPENED).setPackage(packageName))
        initTts()
        createOrbWindow()
        connectAndStartVoice()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        intent?.getStringExtra("active_package")?.let { currentPackage = it }
        if (intent?.hasExtra("can_see_screen") == true) {
            currentCanSee = intent.getBooleanExtra("can_see_screen", false)
        }
        return START_NOT_STICKY
    }

    private fun startOverlayForeground() {
        val channelId = "jeff_overlay_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "שיחה קולית עם ג'ף",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }
        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("ג'ף מקשיב")
            .setContentText("שיחה קולית פעילה מעל המסך")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        startForeground(102, notification)
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            if (status == TextToSpeech.SUCCESS) {
                tts?.language = Locale("he", "IL")
                ttsReady = true
            }
        }
    }

    private fun speakFallback(text: String) {
        mainHandler.post {
            if (ttsReady) {
                tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jeff_msg")
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOrbWindow() {
        if (containerView != null) return
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val density = resources.displayMetrics.density
        val boxPx = (96 * density).toInt()
        val orbPx = (72 * density).toInt()
        val closePx = (24 * density).toInt()

        val root = FrameLayout(this)

        val orb = View(this).apply {
            background = createOrbDrawable("#38BDF8", "#0284C7", "#BAE6FD")
            elevation = 16f
        }
        orbView = orb

        val orbLp = FrameLayout.LayoutParams(orbPx, orbPx, Gravity.CENTER)
        root.addView(orb, orbLp)

        val closeBtn = TextView(this).apply {
            text = "×"
            setTextColor(Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#CC0F172A"))
                setStroke(2, Color.parseColor("#64748B"))
            }
            setOnClickListener { stopSelf() }
        }
        val closeLp = FrameLayout.LayoutParams(closePx, closePx, Gravity.TOP or Gravity.END)
        root.addView(closeBtn, closeLp)

        val params = WindowManager.LayoutParams(
            boxPx,
            boxPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = (84 * density).toInt()
        }
        layoutParams = params

        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false

        orb.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startX = params.x
                    startY = params.y
                    touchX = event.rawX
                    touchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchX).toInt()
                    val dy = (event.rawY - touchY).toInt()
                    if (abs(dx) > 12 || abs(dy) > 12) moved = true
                    if (moved) {
                        params.x = startX + dx
                        params.y = startY - dy
                        windowManager?.updateViewLayout(root, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        onOrbTapped()
                    }
                    true
                }
                else -> false
            }
        }

        containerView = root
        windowManager?.addView(root, params)
    }

    private fun onOrbTapped() {
        if (webSocket == null) {
            connectAndStartVoice()
            return
        }
        val nextMute = !isMuted.get()
        isMuted.set(nextMute)
        updateOrbVisual(if (nextMute) "muted" else "listening")
    }

    private fun createOrbDrawable(c1: String, c2: String, stroke: String): GradientDrawable {
        return GradientDrawable(
            GradientDrawable.Orientation.TR_BL,
            intArrayOf(Color.parseColor(c1), Color.parseColor(c2))
        ).apply {
            shape = GradientDrawable.OVAL
            setStroke(5, Color.parseColor(stroke))
        }
    }

    private fun updateOrbVisual(state: String, scale: Float = 1f) {
        mainHandler.post {
            val v = orbView ?: return@post
            when (state) {
                "connecting" -> v.background = createOrbDrawable("#F59E0B", "#B45309", "#FDE68A")
                "speaking" -> v.background = createOrbDrawable("#60A5FA", "#4F46E5", "#E0F2FE")
                "muted" -> v.background = createOrbDrawable("#475569", "#1E293B", "#94A3B8")
                else -> v.background = createOrbDrawable("#38BDF8", "#0284C7", "#BAE6FD")
            }
            v.animate().scaleX(scale).scaleY(scale).setDuration(90).start()
        }
    }

    private fun connectAndStartVoice() {
        stopVoiceStreaming()
        updateOrbVisual("connecting")
        initAudioTrack()

        val reqBuilder = Request.Builder()
            .url(BuildConfig.JEFF_WS_URL)
            .addHeader("Origin", BuildConfig.JEFF_WEB_URL)

        val cookie = CookieManager.getInstance().getCookie(BuildConfig.JEFF_WEB_URL)
        if (!cookie.isNullOrBlank()) {
            reqBuilder.addHeader("Cookie", cookie)
        }

        webSocket = client.newWebSocket(reqBuilder.build(), object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                val startJson = JSONObject().apply {
                    put("type", "start")
                    put("activeApp", currentPackage)
                    put("appLabel", "מסך הבית")
                    put("canSeeScreen", false)
                    put("screenSource", "none")
                    put("voiceName", "Puck")
                }
                ws.send(startJson.toString())
            }

            override fun onMessage(ws: WebSocket, text: String) {
                try {
                    val msg = JSONObject(text)
                    when (msg.optString("type")) {
                        "ready" -> {
                            updateOrbVisual("listening")
                            startMicCapture()
                        }
                        "audio" -> {
                            val b64 = msg.optString("data")
                            if (b64.isNotEmpty()) {
                                val pcm = Base64.decode(b64, Base64.DEFAULT)
                                val evenLen = pcm.size - (pcm.size % 2)
                                if (evenLen > 0) {
                                    audioTrack?.write(pcm, 0, evenLen)
                                }
                                updateOrbVisual("speaking", 1.12f)
                            }
                        }
                        "interrupted", "turnComplete" -> {
                            if (msg.optString("type") == "interrupted") {
                                try {
                                    audioTrack?.pause()
                                    audioTrack?.flush()
                                    audioTrack?.play()
                                } catch (_: Exception) {
                                    // ignore
                                }
                            }
                            updateOrbVisual(if (isMuted.get()) "muted" else "listening", 1f)
                        }
                        "error" -> {
                            speakFallback(msg.optString("message", "אירעה שגיאה בחיבור לג'ף"))
                            updateOrbVisual("muted")
                        }
                    }
                } catch (_: Exception) {
                    // ignore malformed message
                }
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                webSocket = null
                stopMicOnly()
                updateOrbVisual("muted")
                speakFallback("יש לפתוח את אפליקציית ג'ף פעם אחת ולהתחבר לחשבון")
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                webSocket = null
                stopMicOnly()
            }
        })
    }

    private fun initAudioTrack() {
        val sampleRate = 24000
        val minBuf = AudioTrack.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build().apply {
                play()
            }
    }

    @SuppressLint("MissingPermission")
    private fun startMicCapture() {
        if (isRecording.get()) return
        val sampleRate = 16000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val recorder = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minBuf * 2
        )
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        audioRecord = recorder
        isRecording.set(true)
        recorder.startRecording()

        recordThread = Thread {
            val buf = ByteArray(2048)
            while (isRecording.get()) {
                val read = recorder.read(buf, 0, buf.size)
                if (read > 0 && !isMuted.get()) {
                    val b64 = Base64.encodeToString(buf, 0, read, Base64.NO_WRAP)
                    val payload = JSONObject().apply {
                        put("type", "audio")
                        put("data", b64)
                    }.toString()
                    webSocket?.send(payload)
                }
            }
        }.apply { start() }
    }

    private fun stopMicOnly() {
        isRecording.set(false)
        try {
            recordThread?.join(250)
        } catch (_: Exception) {
            // ignore
        }
        recordThread = null
        try {
            audioRecord?.stop()
        } catch (_: Exception) {
            // ignore
        }
        audioRecord?.release()
        audioRecord = null
    }

    private fun stopVoiceStreaming() {
        stopMicOnly()
        try {
            webSocket?.close(1000, "closed")
        } catch (_: Exception) {
            // ignore
        }
        webSocket = null
        try {
            audioTrack?.stop()
        } catch (_: Exception) {
            // ignore
        }
        audioTrack?.release()
        audioTrack = null
    }

    override fun onDestroy() {
        stopVoiceStreaming()
        tts?.stop()
        tts?.shutdown()
        tts = null
        containerView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {
                // ignore
            }
        }
        containerView = null
        orbView = null
        sendBroadcast(Intent(JeffWakeWordService.ACTION_OVERLAY_CLOSED).setPackage(packageName))
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
