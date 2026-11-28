package com.vessel.voyageeta

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import org.json.JSONObject

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private val mainHandler = Handler(Looper.getMainLooper())
    private var locationManager: LocationManager? = null
    private var activeSingleFixListener: LocationListener? = null
    private var singleFixTimeoutRunnable: Runnable? = null

    private var pendingAction: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val fine = result[Manifest.permission.ACCESS_FINE_LOCATION] == true
        val coarse = result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (fine || coarse || hasLocationPermission()) {
            val action = pendingAction
            pendingAction = null
            action?.invoke()
        } else {
            pendingAction = null
            evalJs("window.onNativeGpsError && window.onNativeGpsError('위치 권한이 거부되었습니다. 설정에서 위치 권한을 허용해 주세요.')")
        }
    }

    private val sogReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != SpeedMonitorService.BROADCAST_SOG_UPDATE) return
            val json = JSONObject().apply {
                put("running", intent.getBooleanExtra(SpeedMonitorService.EXTRA_RUNNING, false))
                put("lat", intent.getDoubleExtra(SpeedMonitorService.EXTRA_LAT, 0.0))
                put("lon", intent.getDoubleExtra(SpeedMonitorService.EXTRA_LON, 0.0))
                put("sog", intent.getDoubleExtra(SpeedMonitorService.EXTRA_SOG, 0.0))
                put("cog", intent.getDoubleExtra(SpeedMonitorService.EXTRA_COG, 0.0))
                put("accuracy", intent.getFloatExtra(SpeedMonitorService.EXTRA_ACCURACY, 0f).toDouble())
                put("isOver", intent.getBooleanExtra(SpeedMonitorService.EXTRA_IS_OVER, false))
                put("overCount", intent.getIntExtra(SpeedMonitorService.EXTRA_OVER_COUNT, 0))
                put("limit", intent.getDoubleExtra(SpeedMonitorService.EXTRA_LIMIT_KNOTS, 9.8))
                put("zone", intent.getStringExtra(SpeedMonitorService.EXTRA_ZONE_NAME) ?: "")
            }
            evalJs("window.onMonitorUpdate && window.onMonitorUpdate(${json})")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager

        webView = WebView(this).apply {
            setBackgroundColor(0xFF070D16.toInt())
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            // Allow assets index.html (file://) to call HTTPS Open-Meteo API
            @Suppress("DEPRECATION")
            settings.allowUniversalAccessFromFileURLs = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    syncMonitorStateToJs()
                }
            }
        }

        setContentView(webView)
        webView.loadUrl("file:///android_asset/index.html")

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                evalJs("window.handleAndroidBack ? window.handleAndroidBack() : false") { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(
            this,
            sogReceiver,
            IntentFilter(SpeedMonitorService.BROADCAST_SOG_UPDATE),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        syncMonitorStateToJs()
    }

    override fun onStop() {
        super.onStop()
        try {
            unregisterReceiver(sogReceiver)
        } catch (_: Exception) {}
        cancelSingleFix()
    }

    private fun syncMonitorStateToJs() {
        val json = JSONObject().apply {
            put("running", SpeedMonitorService.isRunning)
            put("limit", SpeedMonitorService.currentLimitKnots)
            put("zone", SpeedMonitorService.currentZoneName)
        }
        evalJs("window.onMonitorSync && window.onMonitorSync(${json})")
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun ensurePermissionsThen(action: () -> Unit) {
        val needed = mutableListOf<String>()
        if (!hasLocationPermission()) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION)
            needed.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (needed.isEmpty()) {
            action()
        } else {
            pendingAction = action
            permissionLauncher.launch(needed.toTypedArray())
        }
    }

    private fun performSingleGpsFix() {
        if (!hasLocationPermission()) {
            evalJs("window.onNativeGpsError && window.onNativeGpsError('위치 권한이 필요합니다.')")
            return
        }

        val lm = locationManager ?: return
        cancelSingleFix()

        // First try recent cached GPS fix (< 90s old) for instant response
        try {
            val lastGps = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
            if (lastGps != null && (System.currentTimeMillis() - lastGps.time) < 90_000L) {
                deliverSingleFix(lastGps, "GPS(최근)")
                return
            }
        } catch (_: SecurityException) {}

        val providers = lm.getProviders(true)
        if (!providers.contains(LocationManager.GPS_PROVIDER) && !providers.contains(LocationManager.NETWORK_PROVIDER)) {
            evalJs("window.onNativeGpsError && window.onNativeGpsError('휴대폰 GPS 위치 서비스가 꺼져 있습니다.')")
            return
        }

        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                cancelSingleFix()
                deliverSingleFix(location, location.provider ?: "GPS")
            }
            @Deprecated("Deprecated in API 29")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}
        }
        activeSingleFixListener = listener

        try {
            if (providers.contains(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            }
            if (providers.contains(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            }
        } catch (_: SecurityException) {
            cancelSingleFix()
            evalJs("window.onNativeGpsError && window.onNativeGpsError('GPS 접근 권한 오류')")
            return
        }

        val timeout = Runnable {
            cancelSingleFix()
            // Fallback to older lastKnownLocation if indoor/cabin
            try {
                val fallback = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                    ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
                if (fallback != null) {
                    deliverSingleFix(fallback, "마지막 저장 GPS")
                } else {
                    evalJs("window.onNativeGpsError && window.onNativeGpsError('GPS 신호 미수신(선실 내부). 브릿지 창가에서 재시도하거나 수동 좌표를 입력하세요.')")
                }
            } catch (_: SecurityException) {
                evalJs("window.onNativeGpsError && window.onNativeGpsError('GPS 수신 시간 초과')")
            }
        }
        singleFixTimeoutRunnable = timeout
        mainHandler.postDelayed(timeout, 12_000L)
    }

    private fun cancelSingleFix() {
        singleFixTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        singleFixTimeoutRunnable = null
        activeSingleFixListener?.let {
            try {
                locationManager?.removeUpdates(it)
            } catch (_: Exception) {}
        }
        activeSingleFixListener = null
    }

    private fun deliverSingleFix(loc: Location, source: String) {
        val sog = if (loc.hasSpeed()) loc.speed.toDouble() * 1.9438444924406 else -1.0
        val cog = if (loc.hasBearing()) loc.bearing.toDouble() else -1.0
        val json = JSONObject().apply {
            put("lat", loc.latitude)
            put("lon", loc.longitude)
            put("sog", sog)
            put("cog", cog)
            put("accuracy", loc.accuracy.toDouble())
            put("source", source)
        }
        evalJs("window.onNativeGpsFix && window.onNativeGpsFix(${json})")
    }

    private fun evalJs(script: String, callback: ((String?) -> Unit)? = null) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script) { res -> callback?.invoke(res) }
            }
        }
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun isAndroidApp(): Boolean = true

        @JavascriptInterface
        fun requestSingleGps() {
            runOnUiThread {
                ensurePermissionsThen { performSingleGpsFix() }
            }
        }

        @JavascriptInterface
        fun startSpeedMonitor(limitKnots: Double, zoneName: String) {
            runOnUiThread {
                ensurePermissionsThen {
                    val intent = Intent(this@MainActivity, SpeedMonitorService::class.java).apply {
                        action = SpeedMonitorService.ACTION_START
                        putExtra(SpeedMonitorService.EXTRA_LIMIT_KNOTS, limitKnots)
                        putExtra(SpeedMonitorService.EXTRA_ZONE_NAME, zoneName)
                    }
                    ContextCompat.startForegroundService(this@MainActivity, intent)
                }
            }
        }

        @JavascriptInterface
        fun updateSpeedLimit(limitKnots: Double, zoneName: String) {
            runOnUiThread {
                if (SpeedMonitorService.isRunning) {
                    val intent = Intent(this@MainActivity, SpeedMonitorService::class.java).apply {
                        action = SpeedMonitorService.ACTION_UPDATE_LIMIT
                        putExtra(SpeedMonitorService.EXTRA_LIMIT_KNOTS, limitKnots)
                        putExtra(SpeedMonitorService.EXTRA_ZONE_NAME, zoneName)
                    }
                    startService(intent)
                }
            }
        }

        @JavascriptInterface
        fun stopSpeedMonitor() {
            runOnUiThread {
                val intent = Intent(this@MainActivity, SpeedMonitorService::class.java).apply {
                    action = SpeedMonitorService.ACTION_STOP
                }
                startService(intent)
            }
        }

        @JavascriptInterface
        fun testSpeedAlert(limitKnots: Double, zoneName: String) {
            runOnUiThread {
                ensurePermissionsThen {
                    val intent = Intent(this@MainActivity, SpeedMonitorService::class.java).apply {
                        action = SpeedMonitorService.ACTION_TEST_ALERT
                        putExtra(SpeedMonitorService.EXTRA_LIMIT_KNOTS, limitKnots)
                        putExtra(SpeedMonitorService.EXTRA_ZONE_NAME, zoneName)
                    }
                    startService(intent)
                }
            }
        }

        @JavascriptInterface
        fun openAppBatterySettings() {
            runOnUiThread {
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                    startActivity(intent)
                } catch (_: Exception) {}
            }
        }
    }
}
