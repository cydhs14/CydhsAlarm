package com.cydhs.alarm

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

class MainActivity : Activity(), SensorEventListener {

    companion object {
        private const val REQ_PERMS = 1001
        private const val REQ_FILE_CHOOSER = 1002
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private var assetServer: LocalAssetServer? = null
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var pendingPermRequest: PermissionRequest? = null

    private var sensorManager: SensorManager? = null
    private var proximitySensor: Sensor? = null
    private var proximityRegistered = false
    private var baperanSensor: Sensor? = null
    private var baperanRegistered = false
    private var baperanThreshold = 0.1f
    private var lastBaperanMs = 0L

    @Volatile
    private var alarmState: String = "IDLE"
    private var lastBackPressMs: Long = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Edge-to-edge setup
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
                    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                )
        }
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        proximitySensor = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)
        baperanSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
        }
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#050A14"))
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        rootContainer.addView(
            webView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        setContentView(rootContainer)

        // Configure system bars appearance AFTER setContentView so Flyme/Android 15 honors it
        applyDarkSystemBars()
        rootContainer.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                view.setPadding(sys.left, sys.top, sys.right, sys.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(
                    insets.systemWindowInsetLeft,
                    insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight,
                    insets.systemWindowInsetBottom
                )
            }
            insets
        }
        rootContainer.requestApplyInsets()

        configureWebView()

        AlarmGuardService.onStopMusicRequested = {
            runOnUiThread {
                webView.evaluateJavascript(
                    "if(window.__CYDHS_NATIVE__&&window.__CYDHS_NATIVE__.onNotifStopMusic){window.__CYDHS_NATIVE__.onNotifStopMusic();}",
                    null
                )
            }
        }

        // Start local loopback server to avoid file:// limits for mic/camera/IndexedDB/Qwen HTTP
        val server = LocalAssetServer(assets, 18765)
        val port = server.start()
        assetServer = server

        requestNeededPermissions()
        webView.loadUrl("http://127.0.0.1:$port/sentinel_alarm.html")
    }

    private fun applyDarkSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.setSystemBarsAppearance(
                0,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                    WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = true
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            userAgentString = "$userAgentString CydhsAlarmAPK/1.0"
        }

        webView.addJavascriptInterface(CydhsNativeBridge(), "CydhsNative")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val host = uri.host ?: ""
                if (host == "127.0.0.1" || host == "localhost") {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                val needAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                val needVideo = request.resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                val missing = mutableListOf<String>()
                if (needAudio && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                    missing.add(Manifest.permission.RECORD_AUDIO)
                }
                if (needVideo && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    missing.add(Manifest.permission.CAMERA)
                }
                if (missing.isEmpty()) {
                    runOnUiThread { request.grant(request.resources) }
                } else {
                    pendingPermRequest = request
                    requestPermissions(missing.toTypedArray(), REQ_PERMS)
                }
            }

            override fun onShowFileChooser(
                view: WebView?,
                callback: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback
                val intent = try {
                    params?.createIntent()
                } catch (_: Exception) {
                    Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                    }
                } ?: return false
                return try {
                    startActivityForResult(intent, REQ_FILE_CHOOSER)
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    false
                }
            }

            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("CydhsAlarm")
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult?): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Konfirmasi")
                    .setMessage(message ?: "")
                    .setPositiveButton("Ya") { _, _ -> result?.confirm() }
                    .setNegativeButton("Batal") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onConsoleMessage(msg: ConsoleMessage?): Boolean = super.onConsoleMessage(msg)
        }
    }

    private fun requestNeededPermissions() {
        val perms = mutableListOf(
            Manifest.permission.CAMERA,
            Manifest.permission.RECORD_AUDIO
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_PERMS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) {
            pendingPermRequest?.let { req ->
                val allowed = req.resources.filter { res ->
                    when (res) {
                        PermissionRequest.RESOURCE_AUDIO_CAPTURE ->
                            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE ->
                            checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
                        else -> true
                    }
                }.toTypedArray()
                runOnUiThread {
                    if (allowed.isNotEmpty()) req.grant(allowed) else req.deny()
                }
                pendingPermRequest = null
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_FILE_CHOOSER) {
            val cb = filePathCallback ?: return
            filePathCallback = null
            if (resultCode != RESULT_OK || data == null) {
                cb.onReceiveValue(null)
                return
            }
            val clipData = data.clipData
            val results = when {
                clipData != null && clipData.itemCount > 0 -> {
                    Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
                }
                data.data != null -> arrayOf(data.data!!)
                else -> null
            }
            cb.onReceiveValue(results)
        }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val type = event?.sensor?.type ?: return
        if (type == Sensor.TYPE_LINEAR_ACCELERATION || type == Sensor.TYPE_ACCELEROMETER) {
            if (!baperanRegistered) return
            val v = event.values ?: return
            val mag = kotlin.math.sqrt((v[0]*v[0] + v[1]*v[1] + v[2]*v[2]).toDouble()).toFloat()
            val now = System.currentTimeMillis()
            if (mag >= baperanThreshold && now - lastBaperanMs > 800L) {
                lastBaperanMs = now
                runOnUiThread {
                    runOnUiThread { webView.evaluateJavascript("window.onBaperanTriggered && window.onBaperanTriggered(" + mag + ");", null) }
                }
            }
            return
        }
        if (type != Sensor.TYPE_PROXIMITY) return
        val distance = event.values.getOrNull(0) ?: return
        val maxRange = proximitySensor?.maximumRange ?: 5f
        val isNear = distance < maxRange && distance < 5f
        val js = "if(window.__CYDHS_NATIVE__&&window.__CYDHS_NATIVE__.onProximity){window.__CYDHS_NATIVE__.onProximity($isNear,$distance,$maxRange);}"
        runOnUiThread { webView.evaluateJavascript(js, null) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun registerProximity(enable: Boolean) {
        val sm = sensorManager ?: return
        val ps = proximitySensor ?: return
        if (enable && !proximityRegistered) {
            sm.registerListener(this, ps, SensorManager.SENSOR_DELAY_UI)
            proximityRegistered = true
        } else if (!enable && proximityRegistered) {
            sm.unregisterListener(this, ps)
            proximityRegistered = false
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (alarmState == "ARMED" || alarmState == "TRIGGERED" || alarmState == "ARMING") {
            Toast.makeText(this, "Alarm aktif — masukkan PIN untuk mematikan!", Toast.LENGTH_SHORT).show()
            webView.evaluateJavascript(
                "if(window.__CYDHS_NATIVE__&&window.__CYDHS_NATIVE__.onBackBlocked){window.__CYDHS_NATIVE__.onBackBlocked();}",
                null
            )
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastBackPressMs < 1800L) {
            moveTaskToBack(true)
        } else {
            lastBackPressMs = now
            Toast.makeText(this, "Tekan sekali lagi untuk ke latar belakang", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        registerProximity(false)
        AlarmGuardService.onStopMusicRequested = null
        if (alarmState == "IDLE") {
            stopService(Intent(this, AlarmGuardService::class.java).apply {
                action = AlarmGuardService.ACTION_STOP
            })
        }
        assetServer?.stop()
        assetServer = null
        webView.destroy()
        super.onDestroy()
    }

    inner class CydhsNativeBridge {

        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun hasProximitySensor(): Boolean = proximitySensor != null

        @JavascriptInterface
        fun setProximityEnabled(enabled: Boolean) {
            runOnUiThread { registerProximity(enabled) }

        @JavascriptInterface
        fun hasBaperanSensor(): Boolean = baperanSensor != null

        @JavascriptInterface
        fun setBaperanEnabled(enabled: Boolean) {
            runOnUiThread { registerBaperan(enabled) }
        }

        @JavascriptInterface
        fun setBaperanSensitivity(threshold: Float) {
            baperanThreshold = threshold.coerceIn(0.05f, 2.0f)
        }
        }

        @JavascriptInterface
        fun setAlarmState(state: String, title: String, subtitle: String) {
            alarmState = state.uppercase()
            if (alarmState == "IDLE" && !AlarmGuardService.isRunning) {
                return
            }
            val intent = Intent(this@MainActivity, AlarmGuardService::class.java).apply {
                action = if (alarmState == "IDLE") AlarmGuardService.ACTION_UPDATE else AlarmGuardService.ACTION_START
                putExtra(AlarmGuardService.EXTRA_TITLE, title)
                putExtra(AlarmGuardService.EXTRA_SUBTITLE, subtitle)
            }
            if (alarmState != "IDLE") {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        @JavascriptInterface
        fun startGuardService(title: String, subtitle: String) {
            val intent = Intent(this@MainActivity, AlarmGuardService::class.java).apply {
                action = AlarmGuardService.ACTION_START
                putExtra(AlarmGuardService.EXTRA_TITLE, title)
                putExtra(AlarmGuardService.EXTRA_SUBTITLE, subtitle)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        @JavascriptInterface
        fun stopGuardService() {
            val intent = Intent(this@MainActivity, AlarmGuardService::class.java).apply {
                action = AlarmGuardService.ACTION_STOP
            }
            startService(intent)
        }

        @JavascriptInterface
        fun setTorchStrobe(enabled: Boolean) {
            val intent = Intent(this@MainActivity, AlarmGuardService::class.java).apply {
                action = AlarmGuardService.ACTION_TORCH
                putExtra(AlarmGuardService.EXTRA_ENABLED, enabled)
            }
            startService(intent)
        }

        @JavascriptInterface
        fun setVibration(enabled: Boolean) {
            val intent = Intent(this@MainActivity, AlarmGuardService::class.java).apply {
                action = AlarmGuardService.ACTION_VIBRATE
                putExtra(AlarmGuardService.EXTRA_ENABLED, enabled)
            }
            startService(intent)
        }

        @JavascriptInterface
        fun keepScreenOn(enabled: Boolean) {
            runOnUiThread {
                if (enabled) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }

        @JavascriptInterface
        fun requestBatteryOptimizationExemption() {
            runOnUiThread {
                try {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                            data = Uri.parse("package:$packageName")
                        }
                        startActivity(intent)
                    } else {
                        Toast.makeText(this@MainActivity, "Sudah dikecualikan dari hemat baterai", Toast.LENGTH_SHORT).show()
                    }
                } catch (_: Exception) {
                    openAppSettings()
                }
            }
        }

        @JavascriptInterface
        fun openAppSettings() {
            runOnUiThread {
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.parse("package:$packageName")
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun saveWavToDownloads(rawFilename: String, base64Data: String): String {
            val safeName = rawFilename.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "cydhsalarm_trim.wav" }
            val filename = if (safeName.endsWith(".wav", ignoreCase = true)) safeName else "$safeName.wav"
            return try {
                val cleanB64 = base64Data.substringAfter(",")
                val bytes = Base64.decode(cleanB64, Base64.DEFAULT)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val cv = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, filename)
                        put(MediaStore.Downloads.MIME_TYPE, "audio/wav")
                        put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/CydhsAlarm")
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        ?: throw IllegalStateException("Gagal membuat entry MediaStore")
                    contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                        ?: throw IllegalStateException("Gagal menulis stream file")
                    JSONObject().put("ok", true).put("path", "Downloads/CydhsAlarm/$filename").toString()
                } else {
                    @Suppress("DEPRECATION")
                    val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CydhsAlarm")
                    if (!dir.exists()) dir.mkdirs()
                    val outFile = File(dir, filename)
                    FileOutputStream(outFile).use { it.write(bytes) }
                    JSONObject().put("ok", true).put("path", outFile.absolutePath).toString()
                }
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "Gagal menyimpan").toString()
            }
        }

        @JavascriptInterface
        fun copyToClipboard(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("CydhsAlarm", text))
            }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun registerBaperan(enable: Boolean) {
        val sm = sensorManager ?: return
        val bs = baperanSensor ?: return
        if (enable && !baperanRegistered) {
            sm.registerListener(this, bs, SensorManager.SENSOR_DELAY_GAME)
            baperanRegistered = true
        } else if (!enable && baperanRegistered) {
            sm.unregisterListener(this, bs)
            baperanRegistered = false
        }
    }
}
