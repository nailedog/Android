package com.example.esp32_test

import android.graphics.Bitmap
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.*
import android.util.Log
import android.widget.SeekBar
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import com.example.esp32_test.databinding.ActivityMainBinding
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import okhttp3.*
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var faceDetector: FaceDetector
    private var udpFrameReceiver: UdpFrameReceiver? = null
    private var previewBitmap: Bitmap? = null
    private val pendingPreviewFrame = AtomicReference<Bitmap?>(null)
    private val previewUpdatePosted = AtomicBoolean(false)

    private var okHttpClient: OkHttpClient? = null
    private var esp32Network: Network? = null
    private lateinit var connectivityManager: ConnectivityManager
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    private val reconnectHandler = Handler(Looper.getMainLooper())
    private val alarmHandler = Handler(Looper.getMainLooper())

    private var reconnectCount = 0
    private val MAX_RECONNECTS = 5

    private var isWifiConnected = false
    private var isTrackingActive = false
    private val isFaceDetecting = AtomicBoolean(false)

    private var eyesClosedStartTime = 0L
    private var hasSentBlinkCommand = false
    private var hasSentOffCommand = false

    // Settings
    private var eyeCloseThreshold = 0.5f
    private var closedDurationMs = 1000L
    private var useFlashlight = true
    private var selectedSoundIndex = 1

    // Alarm
    private var toneGenerator: ToneGenerator? = null
    private var alarmRunnable: Runnable? = null
    private var isAlarmActive = false

    private val ESP32_SSID      = "ESP32-CAM-AP"
    private val ESP32_PASSWORD  = "fiwi@768FU\$#Nooo"
    private val ESP32_LED_BLINK = "http://192.168.4.1/led?state=blink"
    private val ESP32_LED_OFF   = "http://192.168.4.1/led?state=off"
    private val ESP32_STREAM    = "http://192.168.4.1:81/stream"
    private val FRAME_INTERVAL_MS = 500L
    private var lastDetectionAtMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        connectivityManager = getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager

        faceDetector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .build()
        )

        try { toneGenerator = ToneGenerator(AudioManager.STREAM_ALARM, 100) }
        catch (e: Exception) { Log.e("DriveSafe", "ToneGenerator error", e) }

        setupConnectButton()
        setupSoundButtons()
        setupFlashlightSwitch()
        setupTimeoutControls()
        setupSensitivitySlider()
    }

    override fun onPause() {
        super.onPause()
        isFaceDetecting.set(false)
    }

    override fun onResume() {
        super.onResume()
    }

    // ── Connect button ──────────────────────────────────────────────────────

    private fun setupConnectButton() {
        binding.connectButton.setOnClickListener {
            when {
                isTrackingActive -> stopAll()
                isWifiConnected  -> startStream()
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> connectToEsp32()
                else -> Toast.makeText(this, "Requires Android 10+", Toast.LENGTH_LONG).show()
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun connectToEsp32() {
        // Снимаем старый callback чтобы не было дубликатов
        networkCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (e: Exception) { }
        }
        networkCallback = null

        Toast.makeText(this, "Connecting to ESP32...", Toast.LENGTH_SHORT).show()

        val specifier = WifiNetworkSpecifier.Builder()
            .setSsid(ESP32_SSID)
            .setWpa2Passphrase(ESP32_PASSWORD)
            .setIsHiddenSsid(true)
            .build()

        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .setNetworkSpecifier(specifier)
            .build()

        networkCallback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                esp32Network = network
                connectivityManager.bindProcessToNetwork(network)
                okHttpClient = OkHttpClient.Builder()
                    .socketFactory(network.socketFactory)
                    .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                    .retryOnConnectionFailure(true)
                    .build()
                runOnUiThread {
                    isWifiConnected = true
                    Toast.makeText(this@MainActivity, "Connected!", Toast.LENGTH_SHORT).show()
                    startStream()
                }
            }
            override fun onLost(network: Network) {
                runOnUiThread {
                    Log.w("DriveSafe", "WiFi lost")
                    isWifiConnected = false
                    esp32Network = null
                    okHttpClient = null
                    connectivityManager.bindProcessToNetwork(null)
                    stopStreamOnly("ESP32 disconnected")
                }
            }
            override fun onUnavailable() {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "ESP32 not found", Toast.LENGTH_LONG).show()
                }
            }
        }
        connectivityManager.requestNetwork(request, networkCallback!!)
    }

    // ── Stream ──────────────────────────────────────────────────────────────

    private fun startStream() {
        reconnectHandler.removeCallbacksAndMessages(null)
        isFaceDetecting.set(false)
        eyesClosedStartTime = 0L
        hasSentBlinkCommand = false
        hasSentOffCommand = false
        lastDetectionAtMs = 0L

        stopStreamReader()

        isTrackingActive = true
        updateButtonState()

        udpFrameReceiver = UdpFrameReceiver(esp32Network).also { recv ->
            recv.start(
                onFrame = { frame -> showFrame(frame) },
                onError = { err ->
                    Log.e("DriveSafe", "UDP error: ${err.message}", err)
                    runOnUiThread { scheduleReconnect() }
                }
            )
        }
    }

    private fun scheduleReconnect() {
        reconnectHandler.removeCallbacksAndMessages(null)
        stopStreamReader()
        isFaceDetecting.set(false)
        isTrackingActive = false
        updateButtonState()

        if (isWifiConnected && reconnectCount < MAX_RECONNECTS) {
            reconnectCount++
            Log.w("DriveSafe", "Reconnect $reconnectCount/$MAX_RECONNECTS")
            binding.eyeStatusText.text = "Reconnecting ($reconnectCount/$MAX_RECONNECTS)..."
            reconnectHandler.postDelayed({
                if (isWifiConnected) startStream()
            }, 2000L)
        } else {
            reconnectCount = 0
            stopStreamOnly("Stream lost. Tap button to reconnect.")
        }
    }

    private fun stopStreamOnly(message: String) {
        reconnectHandler.removeCallbacksAndMessages(null)
        reconnectCount = 0
        stopStreamReader()
        isTrackingActive = false
        isFaceDetecting.set(false)
        stopAlarm()
        updateButtonState()
        binding.eyeStatusText.text = getString(R.string.eye_open_99)
        if (message.isNotEmpty()) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun stopAll() {
        stopStreamOnly("")
        isWifiConnected = false
        sendLedCommand(ESP32_LED_OFF)
        connectivityManager.bindProcessToNetwork(null)
        networkCallback?.let {
            try { connectivityManager.unregisterNetworkCallback(it) } catch (e: Exception) { }
        }
        networkCallback = null
        okHttpClient = null
        esp32Network = null
        updateButtonState()
    }

    private fun updateButtonState() {
        if (isTrackingActive) {
            binding.connectButton.text = "Stop my journey"
            binding.connectButton.setBackgroundResource(R.drawable.red_button_background)
        } else {
            binding.connectButton.text = getString(R.string.start_my_journey)
            binding.connectButton.setBackgroundResource(R.drawable.green_button_background)
        }
    }

    // ── Face detection ──────────────────────────────────────────────────────

    private fun showFrame(frame: Bitmap) {
        val oldPending = pendingPreviewFrame.getAndSet(frame)
        oldPending?.takeIf { !it.isRecycled }?.recycle()

        if (!previewUpdatePosted.compareAndSet(false, true)) return

        runOnUiThread {
            previewUpdatePosted.set(false)
            val newestFrame = pendingPreviewFrame.getAndSet(null) ?: return@runOnUiThread
            val oldBitmap = previewBitmap
            previewBitmap = newestFrame
            binding.cameraPreview.setImageBitmap(newestFrame)
            oldBitmap?.takeIf { !it.isRecycled }?.recycle()
            maybeRunFaceDetection(newestFrame)
        }
    }

    private fun maybeRunFaceDetection(frame: Bitmap) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDetectionAtMs < FRAME_INTERVAL_MS) return
        if (!isFaceDetecting.compareAndSet(false, true)) return

        lastDetectionAtMs = now
        val detectionFrame = frame.copy(Bitmap.Config.ARGB_8888, false)
        runFaceDetection(detectionFrame)
    }

    private fun runFaceDetection(frame: Bitmap) {
        faceDetector.process(InputImage.fromBitmap(frame, 0))
            .addOnSuccessListener { faces ->
        frame.recycle(); isFaceDetecting.set(false)
                if (faces.isNotEmpty()) processFirstFace(faces[0])
                else { binding.eyeStatusText.text = "No face detected"; onEyesOpen() }
            }
            .addOnFailureListener {
                frame.recycle(); isFaceDetecting.set(false)
                binding.eyeStatusText.text = "Detection error"; onEyesOpen()
            }
    }

    private fun processFirstFace(face: Face) {
        val left  = face.leftEyeOpenProbability ?: 1f
        val right = face.rightEyeOpenProbability ?: 1f
        val avg   = (left + right) / 2f
        binding.eyeStatusText.text = "Eyes open: ${(avg * 100).toInt()}%" +
            if (avg < eyeCloseThreshold && isTrackingActive) " ⚠️" else ""

        if (!isTrackingActive) return
        if (left < eyeCloseThreshold && right < eyeCloseThreshold) {
            if (eyesClosedStartTime == 0L) eyesClosedStartTime = System.currentTimeMillis()
            if (System.currentTimeMillis() - eyesClosedStartTime >= closedDurationMs && !hasSentBlinkCommand) {
                triggerAlarm(); hasSentBlinkCommand = true; hasSentOffCommand = false
            }
        } else onEyesOpen()
    }

    private fun onEyesOpen() {
        eyesClosedStartTime = 0L
        if (hasSentBlinkCommand && !hasSentOffCommand) {
            stopAlarm(); hasSentOffCommand = true; hasSentBlinkCommand = false
        }
    }

    // ── Alarm ───────────────────────────────────────────────────────────────

    private fun triggerAlarm() {
        if (isAlarmActive) return
        isAlarmActive = true
        startAlarmSound()
        if (useFlashlight) sendLedCommand(ESP32_LED_BLINK)
        alarmHandler.postDelayed({ if (isAlarmActive) { stopAlarm(); hasSentBlinkCommand = false } }, 5000)
    }

    private fun stopAlarm() {
        if (!isAlarmActive) return
        isAlarmActive = false
        stopAlarmSound()
        if (useFlashlight) sendLedCommand(ESP32_LED_OFF)
        alarmHandler.removeCallbacksAndMessages(null)
    }

    private fun startAlarmSound() {
        val tone = when (selectedSoundIndex) {
            0 -> ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD
            1 -> ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK
            2 -> ToneGenerator.TONE_CDMA_HIGH_L
            else -> ToneGenerator.TONE_CDMA_MED_L
        }
        alarmRunnable = object : Runnable {
            override fun run() {
                if (isAlarmActive) { toneGenerator?.startTone(tone, 500); alarmHandler.postDelayed(this, 600) }
            }
        }
        alarmRunnable?.let { alarmHandler.post(it) }
    }

    private fun stopAlarmSound() {
        alarmRunnable?.let { alarmHandler.removeCallbacks(it) }
        alarmRunnable = null
        try { toneGenerator?.stopTone() } catch (e: Exception) { }
    }

    // ── LED ─────────────────────────────────────────────────────────────────

    private fun sendLedCommand(url: String) {
        val client = okHttpClient ?: return
        try {
            client.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {}
                override fun onResponse(call: Call, response: Response) { response.close() }
            })
        } catch (e: Exception) {}
    }

    // ── UI controls ─────────────────────────────────────────────────────────

    private fun setupSoundButtons() {
        val buttons = arrayOf(binding.soundButton1, binding.soundButton2, binding.soundButton3, binding.soundButton4)
        buttons.forEachIndexed { i, btn ->
            btn.setOnClickListener {
                selectedSoundIndex = i
                buttons.forEachIndexed { j, b ->
                    b.setBackgroundResource(if (j == i) R.drawable.sound_button_selected_background else R.drawable.sound_button_background)
                }
                val tone = when (i) {
                    0 -> ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD
                    1 -> ToneGenerator.TONE_CDMA_EMERGENCY_RINGBACK
                    2 -> ToneGenerator.TONE_CDMA_HIGH_L
                    else -> ToneGenerator.TONE_CDMA_MED_L
                }
                try { toneGenerator?.startTone(tone, 1000) } catch (e: Exception) {}
            }
        }
    }

    private fun setupFlashlightSwitch() {
        binding.flashlightSwitch.setOnCheckedChangeListener { _, checked -> useFlashlight = checked }
    }

    private fun setupTimeoutControls() {
        updateTimeoutDisplay()
        binding.decreaseTimeoutBtn.setOnClickListener {
            if (closedDurationMs > 600L) { closedDurationMs -= 200L; updateTimeoutDisplay() }
        }
        binding.increaseTimeoutBtn.setOnClickListener {
            if (closedDurationMs < 2400L) { closedDurationMs += 200L; updateTimeoutDisplay() }
        }
    }

    private fun updateTimeoutDisplay() {
        binding.timeoutValueTv.text = "${closedDurationMs / 1000f} sec."
    }

    private fun setupSensitivitySlider() {
        binding.sensitivitySeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                eyeCloseThreshold = (20 + progress) / 100f
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    // ── Lifecycle ───────────────────────────────────────────────────────────

    override fun onDestroy() {
        super.onDestroy()
        reconnectHandler.removeCallbacksAndMessages(null)
        alarmHandler.removeCallbacksAndMessages(null)
        stopStreamReader()
        faceDetector.close()
        try { toneGenerator?.release() } catch (e: Exception) {}
        networkCallback?.let { try { connectivityManager.unregisterNetworkCallback(it) } catch (e: Exception) {} }
        connectivityManager.bindProcessToNetwork(null)
    }

    private fun stopStreamReader() {
        udpFrameReceiver?.stop()
        udpFrameReceiver = null
        pendingPreviewFrame.getAndSet(null)?.takeIf { !it.isRecycled }?.recycle()
        previewUpdatePosted.set(false)
        previewBitmap?.takeIf { !it.isRecycled }?.recycle()
        previewBitmap = null
        binding.cameraPreview.setImageDrawable(null)
    }
}
