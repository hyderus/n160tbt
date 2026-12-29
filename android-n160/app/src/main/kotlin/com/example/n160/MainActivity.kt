package com.example.n160

import android.Manifest
import android.annotation.SuppressLint
import android.content.*
import android.content.pm.PackageManager
import android.net.Uri
import android.os.*
import android.util.Log
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import android.provider.MediaStore
import android.provider.Settings
import android.text.TextUtils
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothAdapter
import android.service.notification.NotificationListenerService
import java.io.File

import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat

class MainActivity : ComponentActivity(), BajajBleManager.BleListener, GoogleMapsNotificationListener.Companion.GmapsListener, BajajBleService.TripMetricsListener {

    companion object {
        private const val TAG = "MainActivity"
        private const val PERMISSION_REQUEST_CODE = 101
    }

    private lateinit var webView: WebView
    private lateinit var bleManager: BajajBleManager
    private lateinit var updateManager: AppUpdateManager
    private var serviceBound = false
    private var rootLayout: android.widget.FrameLayout? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null
    private var cameraTempUri: Uri? = null

    private var pendingCameraDocKey: String? = null
    private var pendingCameraSide: String? = null
    private var directCameraTempUri: Uri? = null

    private val directCameraLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val docKey = pendingCameraDocKey
        val side = pendingCameraSide
        pendingCameraDocKey = null
        pendingCameraSide = null

        if (result.resultCode == android.app.Activity.RESULT_OK && docKey != null) {
            val photoFile = File(cacheDir, "direct_scan_temp.jpg")
            if (photoFile.exists() && photoFile.length() > 0) {
                try {
                    val bytes = photoFile.readBytes()
                    val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                    val dataUrl = "data:image/jpeg;base64,$b64"
                    webView.post {
                        webView.evaluateJavascript("if (window.onCameraPhotoCaptured) { window.onCameraPhotoCaptured('$docKey', '${side ?: "front"}', '$dataUrl'); }", null)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed reading direct camera photo", e)
                }
            }
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileUploadCallback
        if (callback == null) return@registerForActivityResult

        var results: Array<Uri>? = null
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val intentData = result.data
            val dataUri = intentData?.data
            if (dataUri != null) {
                results = arrayOf(dataUri)
            } else if (intentData?.clipData != null) {
                val clipData = intentData.clipData!!
                val list = ArrayList<Uri>()
                for (i in 0 until clipData.itemCount) {
                    list.add(clipData.getItemAt(i).uri)
                }
                results = list.toTypedArray()
            } else if (cameraTempUri != null) {
                val photoFile = File(cacheDir, "scan_temp.jpg")
                if (photoFile.exists() && photoFile.length() > 0) {
                    results = arrayOf(cameraTempUri!!)
                }
            }
        }
        callback.onReceiveValue(results)
        fileUploadCallback = null
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            Log.i(TAG, "Connected to BajajBleService")
            serviceBound = true
            val binder = service as? BajajBleService.LocalBinder
            val svc = binder?.getService()
            if (svc != null) {
                bleManager.removeListener(this@MainActivity)
                bleManager = svc.bleManager
                bleManager.addListener(this@MainActivity)
                svc.tripListener = this@MainActivity

                // Sync current state if already connected
                if (bleManager.isConnected) {
                    onConnected(bleManager.connectedName, bleManager.connectedAddress)
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            Log.w(TAG, "Disconnected from BajajBleService")
            serviceBound = false
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Initialize singleton bleManager
        bleManager = BajajBleManager.getInstance(applicationContext)
        bleManager.addListener(this)

        // Initialize update manager
        updateManager = AppUpdateManager(this)

        // Register Google Maps notification listener callback
        GoogleMapsNotificationListener.setListener(this)

        // Start Foreground Service to keep Bluetooth active when user switches apps or locks phone
        startBleForegroundService()

        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                setGeolocationEnabled(true)
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: android.webkit.WebResourceRequest?): Boolean {
                    val url = request?.url?.toString() ?: return false
                    if (url.startsWith("https://www.google.com/maps") || url.startsWith("https://maps.google.com") || url.startsWith("geo:") || url.startsWith("intent:")) {
                        try {
                            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                        } catch (_: Exception) {}
                        return true
                    }
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    BajajBleService.instance?.let { svc ->
                        val pending = svc.getPendingUnsyncedTripsJson()
                        view?.evaluateJavascript("if (window.syncPendingTrips) { window.syncPendingTrips($pending); }", null)
                    }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onGeolocationPermissionsShowPrompt(
                    origin: String?,
                    callback: GeolocationPermissions.Callback?
                ) {
                    callback?.invoke(origin, true, true)
                }

                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    // Cancel any pending callback to avoid lockups
                    fileUploadCallback?.onReceiveValue(null)
                    fileUploadCallback = filePathCallback

                    try {
                        val isCapture = fileChooserParams?.isCaptureEnabled == true

                        // Setup camera destination file
                        val photoFile = File(cacheDir, "scan_temp.jpg")
                        if (photoFile.exists()) {
                            photoFile.delete()
                        }
                        photoFile.createNewFile()
                        cameraTempUri = FileProvider.getUriForFile(
                            this@MainActivity,
                            "${applicationContext.packageName}.fileprovider",
                            photoFile
                        )

                        val cameraIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                            putExtra(MediaStore.EXTRA_OUTPUT, cameraTempUri)
                            clipData = ClipData.newRawUri("scan_photo", cameraTempUri)
                            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }

                        val resolved = packageManager.queryIntentActivities(cameraIntent, PackageManager.MATCH_DEFAULT_ONLY)
                        for (r in resolved) {
                            grantUriPermission(r.activityInfo.packageName, cameraTempUri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }

                        if (isCapture) {
                            fileChooserLauncher.launch(cameraIntent)
                        } else {
                            val getContentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "application/pdf"))
                            }
                            val chooserIntent = Intent(Intent.ACTION_CHOOSER).apply {
                                putExtra(Intent.EXTRA_INTENT, getContentIntent)
                                putExtra(Intent.EXTRA_TITLE, "Select Document or Photo")
                                putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(cameraIntent))
                            }
                            fileChooserLauncher.launch(chooserIntent)
                        }
                        return true
                    } catch (e: Exception) {
                        Log.e(TAG, "onShowFileChooser failed: ${e.message}", e)
                        fileUploadCallback?.onReceiveValue(null)
                        fileUploadCallback = null
                        return false
                    }
                }
            }
            addJavascriptInterface(WebAppInterface(), "AndroidBle")
            loadUrl("file:///android_asset/index.html")
        }

        // Enable edge-to-edge layout
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.parseColor("#0b111e")
        window.navigationBarColor = android.graphics.Color.parseColor("#0b111e")

        val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val initialStatusBarHeight = if (resourceId > 0) resources.getDimensionPixelSize(resourceId) else 0

        val layout = android.widget.FrameLayout(this).apply {
            rootLayout = this
            setBackgroundColor(android.graphics.Color.parseColor("#0b111e"))
            setPadding(0, initialStatusBarHeight, 0, 0)
            addView(
                webView,
                android.widget.FrameLayout.LayoutParams(
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
                    android.widget.FrameLayout.LayoutParams.MATCH_PARENT
                )
            )
        }
        setContentView(layout)

        ViewCompat.setOnApplyWindowInsetsListener(layout) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val topInset = if (insets.top > 0) insets.top else initialStatusBarHeight
            view.setPadding(insets.left, topInset, insets.right, insets.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(layout)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    // Do not kill activity on back press: move task to back so service keeps running
                    moveTaskToBack(true)
                }
            }
        })

        checkAndRequestPermissions()
        handleUpdateIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleUpdateIntent(intent)
    }

    private fun handleUpdateIntent(intent: Intent?) {
        if (intent?.action == "ACTION_OPEN_UPDATE" || intent?.hasExtra("NEW_VERSION_NAME") == true) {
            val name = intent.getStringExtra("NEW_VERSION_NAME") ?: "Latest"
            val code = intent.getIntExtra("NEW_VERSION_CODE", 0)
            val notes = (intent.getStringExtra("RELEASE_NOTES") ?: "").replace("'", "\\'").replace("\n", " ")
            val apkUrl = (intent.getStringExtra("APK_URL") ?: "").replace("'", "\\'")
            webView.postDelayed({
                val js = "if (window.onAppUpdateAvailable) { window.onAppUpdateAvailable('$name', $code, '$notes', '$apkUrl'); if (window.openUpdateModal) { window.openUpdateModal(); } }"
                webView.evaluateJavascript(js, null)
            }, 800)
        }
    }

    private fun startBleForegroundService() {
        val svcIntent = Intent(this, BajajBleService::class.java)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ContextCompat.startForegroundService(this, svcIntent)
            } else {
                startService(svcIntent)
            }
            bindService(svcIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting BajajBleService", e)
        }
    }

    override fun onResume() {
        super.onResume()
        webView.evaluateJavascript("if (window.checkGmapsSyncStatus) { window.checkGmapsSyncStatus(); }", null)
        if (::bleManager.isInitialized && !bleManager.isConnectedOrConnecting()) {
            bleManager.startScan()
        }

        // Rebind notification listener service if enabled for this exact package
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                val cn = ComponentName(this, GoogleMapsNotificationListener::class.java)
                val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
                val isEnabled = flat.split(":").any {
                    it.equals(cn.flattenToString(), ignoreCase = true) ||
                    it.equals(cn.flattenToShortString(), ignoreCase = true) ||
                    it.startsWith("$packageName/")
                }
                if (isEnabled) {
                    NotificationListenerService.requestRebind(cn)
                }
            }
        } catch (e: Exception) {
            Log.d(TAG, "Notification listener requestRebind: ${e.message}")
        }

        // Check for pending APK install after returning from settings
        if (::updateManager.isInitialized) {
            updateManager.checkPendingInstallOnResume()
        }
        webView.post { webView.evaluateJavascript("if (window.checkTripLocationStatus) { window.checkTripLocationStatus(); }", null) }
        BajajBleService.instance?.let { svc ->
            val snap = svc.getLiveTripSnapshotJson()
            val pending = svc.getPendingUnsyncedTripsJson()
            webView.post {
                webView.evaluateJavascript(
                    "try { if (window.onLiveTripSnapshot) { window.onLiveTripSnapshot($snap); } if (window.syncPendingTrips) { window.syncPendingTrips($pending); } } catch(e){}",
                    null
                )
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PERMISSION_REQUEST_CODE) {
            val fineGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val coarseGranted = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!fineGranted && !coarseGranted) {
                Toast.makeText(
                    this,
                    "Location permission is disabled — trip distance, top speed & avg speed may not record properly.",
                    Toast.LENGTH_LONG
                ).show()
            }
            webView.post { webView.evaluateJavascript("if (window.checkTripLocationStatus) { window.checkTripLocationStatus(); }", null) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        GoogleMapsNotificationListener.setListener(null)
        if (serviceBound) {
            try {
                unbindService(serviceConnection)
            } catch (e: Exception) {
                Log.e(TAG, "Error unbinding service", e)
            }
            serviceBound = false
        }
        bleManager.removeListener(this)
    }

    private fun checkAndRequestPermissions() {
        val permissions = mutableListOf<String>()

        // Camera for Document Vault scanning
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.CAMERA)
        }

        // Bluetooth permissions for cluster link (Android 12+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.BLUETOOTH_SCAN)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
            }
        }

        // Notification & Storage permissions
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        // GPS Location permissions for Turn-by-Turn & Ride Tracker
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }

        // Phone Call & Contacts permissions for Cluster Caller ID display
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.READ_PHONE_STATE)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.READ_CALL_LOG)
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            permissions.add(Manifest.permission.READ_CONTACTS)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions.add(Manifest.permission.ANSWER_PHONE_CALLS)
        }

        if (permissions.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, permissions.toTypedArray(), PERMISSION_REQUEST_CODE)
        }
    }

    // --- BajajBleManager.BleListener Implementation ---

    override fun onDeviceDiscovered(name: String, address: String, rssi: Int) {
        val js = "if (window.onBleDeviceFound) { window.onBleDeviceFound('$name', '$address', $rssi); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    override fun onStatusUpdate(status: String) {
        val js = "if (window.onBleStatusUpdate) { window.onBleStatusUpdate('$status'); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    override fun onConnected(name: String, address: String) {
        BajajBleService.instance?.updateNotification("Pulsar N160", "Service active • Connected to $name")
        val js = "if (window.onBleConnected) { window.onBleConnected('$name', '$address'); }"
        webView.post {
            webView.evaluateJavascript(js, null)
            Toast.makeText(this, "Connected to $name", Toast.LENGTH_SHORT).show()
        }
        webView.postDelayed({
            GoogleMapsNotificationListener.retransmitActiveNavIfConnected(applicationContext)
        }, 600)
    }

    override fun onDisconnected(address: String) {
        BajajBleService.instance?.updateNotification("Pulsar N160", "Service active")
        val js = "if (window.onBleDisconnected) { window.onBleDisconnected('$address'); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    override fun onTelemetryReceived(speed: Int, rpm: Int, gear: Int, fuelPct: Int, odoKm: Long) {
        val js = "if (window.onBleTelemetry) { window.onBleTelemetry($speed, $rpm, $gear, $fuelPct, $odoKm); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    override fun onError(message: String) {
        val js = "if (window.onBleError) { window.onBleError('$message'); }"
        webView.post {
            webView.evaluateJavascript(js, null)
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onHeartbeatTick(batteryPct: Int, batteryBars: Int, heartbeatCount: Int) {
        val js = "if (window.onBleHeartbeat) { window.onBleHeartbeat($batteryPct, $batteryBars, $heartbeatCount); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    // --- GoogleMapsNotificationListener.Companion.GmapsListener ---

    override fun onGmapsNavUpdate(
        maneuver: Char,
        distanceMeters: Int,
        street: String,
        roundaboutExit: Int,
        fullText: String,
        totalDistanceMeters: Int,
        etaMinutes: Int
    ) {
        val cleanStreet = street.replace("'", "\\'").replace("\"", "\\\"")
        val cleanText = fullText.replace("'", "\\'").replace("\"", "\\\"").replace("\n", " ").replace("\r", "")
        val js = "if (window.onGmapsNavUpdate) { window.onGmapsNavUpdate('$maneuver', $distanceMeters, '$cleanStreet', $roundaboutExit, '$cleanText', $totalDistanceMeters, $etaMinutes); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    override fun onGmapsNavEnded() {
        val js = "if (window.onGmapsNavEnded) { window.onGmapsNavEnded(); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    // --- BajajBleService.TripMetricsListener ---

    override fun onLiveTripMetrics(snapshotJson: String) {
        val js = "if (window.onLiveTripSnapshot) { window.onLiveTripSnapshot($snapshotJson); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    override fun onTripFinalized(tripJson: String) {
        val js = "if (window.onNativeTripFinalized) { window.onNativeTripFinalized($tripJson); }"
        webView.post { webView.evaluateJavascript(js, null) }
    }

    // --- JavaScript Interface for UI Interactions ---

    inner class WebAppInterface {

        @JavascriptInterface
        fun isNotificationListenerEnabled(): Boolean {
            val cn = ComponentName(this@MainActivity, GoogleMapsNotificationListener::class.java)
            val flat = Settings.Secure.getString(contentResolver, "enabled_notification_listeners") ?: ""
            return flat.split(":").any {
                it.equals(cn.flattenToString(), ignoreCase = true) ||
                it.equals(cn.flattenToShortString(), ignoreCase = true) ||
                it.startsWith("$packageName/")
            }
        }

        @JavascriptInterface
        fun isNotificationAccessGranted(): Boolean = isNotificationListenerEnabled()

        @JavascriptInterface
        fun isBonded(address: String): Boolean {
            return if (::bleManager.isInitialized) bleManager.isBonded(address) else false
        }

        @JavascriptInterface
        fun getBondedClusterAddress(): String? {
            return if (::bleManager.isInitialized) bleManager.getBondedClusterAddress() else null
        }

        @JavascriptInterface
        fun openNotificationAccessSettings() {
            try {
                val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                startActivity(intent)
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Enable Notification Access for N160 UGP. (If greyed out: App Info -> 3 dots -> Allow restricted settings)", Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Open Settings -> Notification Access to enable", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun sendTurnByTurnWithExit(
            maneuverCode: String,
            distanceMeters: Int,
            streetName: String,
            roundaboutExit: Int,
            totalDistanceMeters: Int = 0,
            etaMinutes: Int = 15
        ) {
            bleManager.sendTurnByTurn(maneuverCode, distanceMeters, streetName, roundaboutExit, totalDistanceMeters, etaMinutes)
        }

        @JavascriptInterface
        fun startScan() {
            runOnUiThread {
                checkAndRequestPermissions()
                bleManager.startScan()
            }
        }

        @JavascriptInterface
        fun stopScan() {
            runOnUiThread { bleManager.stopScan() }
        }

        @JavascriptInterface
        fun connect(address: String) {
            runOnUiThread { bleManager.connect(address) }
        }

        @JavascriptInterface
        fun disconnect() {
            runOnUiThread { bleManager.disconnect() }
        }

        @JavascriptInterface
        fun sendTurnByTurn(maneuverId: Int, distanceMeters: Int, streetName: String) {
            bleManager.sendTurnByTurn(maneuverId, distanceMeters, streetName)
        }

        @JavascriptInterface
        fun clearTurnByTurn() {
            bleManager.clearTurnByTurn()
        }

        @JavascriptInterface
        fun sendNotificationAlert(type: Int, senderName: String) {
            bleManager.sendNotificationAlert(type, senderName)
        }

        @JavascriptInterface
        fun simulateSmsAlert(senderName: String) {
            bleManager.sendNotificationAlert(1, senderName)
        }

        @JavascriptInterface
        fun simulateWhatsAppAlert(senderName: String) {
            bleManager.sendNotificationAlert(2, senderName)
        }

        @JavascriptInterface
        fun simulateIncomingCall(callerName: String) {
            bleManager.simulateIncomingCall(callerName)
        }

        @JavascriptInterface
        fun endCall() {
            bleManager.endCall()
        }

        @JavascriptInterface
        fun dismissActiveAlert() {
            bleManager.dismissActiveAlert()
        }

        @JavascriptInterface
        fun setRiderName(name: String) {
            bleManager.setRiderName(name)
        }

        @JavascriptInterface
        fun getRiderName(): String {
            return bleManager.getRiderName()
        }

        @JavascriptInterface
        fun setGreetingMessage(msg: String) {
            bleManager.setGreetingMessage(msg)
        }

        @JavascriptInterface
        fun getGreetingMessage(): String {
            return bleManager.getGreetingMessage()
        }

        @JavascriptInterface
        fun setDynamicGreetingEnabled(enabled: Boolean) {
            bleManager.setDynamicGreetingEnabled(enabled)
        }

        @JavascriptInterface
        fun isDynamicGreetingEnabled(): Boolean {
            return bleManager.isDynamicGreetingEnabled()
        }

        @JavascriptInterface
        fun setAcceptCallOnMButton(enabled: Boolean) {
            bleManager.setAcceptCallOnMButton(enabled)
        }

        @JavascriptInterface
        fun isAcceptCallOnMButton(): Boolean {
            return bleManager.isAcceptCallOnMButton()
        }

        @JavascriptInterface
        fun sendTimeSync() {
            bleManager.sendTimeSync()
        }

        @JavascriptInterface
        fun sendPhoneStatus(batteryPct: Int, signalLevel: Int) {
            bleManager.sendPhoneStatus(batteryPct, signalLevel)
        }

        @JavascriptInterface
        fun startTrip() {
            runOnUiThread {
                if (!hasLocationPermission()) {
                    Toast.makeText(
                        this@MainActivity,
                        "Location permission is off — trip distance & speed may not record properly.",
                        Toast.LENGTH_LONG
                    ).show()
                    requestLocationPermission()
                }
                BajajBleService.instance?.startTrip()
            }
        }

        @JavascriptInterface
        fun stopTrip() {
            runOnUiThread { BajajBleService.instance?.stopTrip() }
        }

        @JavascriptInterface
        fun stopTripAndGetMetrics(): String {
            return BajajBleService.instance?.stopTrip() ?: "{}"
        }

        @JavascriptInterface
        fun exportGpx(filename: String, gpxContent: String) {
            runOnUiThread {
                try {
                    val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val gpxDir = java.io.File(cacheDir, "gpx").apply { mkdirs() }
                    val file = java.io.File(gpxDir, if (safeName.endsWith(".gpx")) safeName else "$safeName.gpx")
                    file.writeText(gpxContent, Charsets.UTF_8)
                    val uri = androidx.core.content.FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        file
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/gpx+xml"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, "Export Ride GPX"))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "GPX export failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun hasLocationPermission(): Boolean {
            return ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                   ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        }

        @JavascriptInterface
        fun isLocationEnabled(): Boolean {
            val lm = getSystemService(Context.LOCATION_SERVICE) as? android.location.LocationManager ?: return false
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    lm.isLocationEnabled
                } else {
                    lm.isProviderEnabled(android.location.LocationManager.GPS_PROVIDER) ||
                    lm.isProviderEnabled(android.location.LocationManager.NETWORK_PROVIDER)
                }
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun requestLocationPermission() {
            runOnUiThread {
                if (!hasLocationPermission()) {
                    ActivityCompat.requestPermissions(
                        this@MainActivity,
                        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                        PERMISSION_REQUEST_CODE
                    )
                } else if (!isLocationEnabled()) {
                    openLocationSettings()
                }
            }
        }

        @JavascriptInterface
        fun openLocationSettings() {
            runOnUiThread {
                try {
                    startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun saveTripLog(tripJson: String) {
            try {
                val prefs = getSharedPreferences("n160_trips", Context.MODE_PRIVATE)
                val arr = org.json.JSONArray(prefs.getString("trips", "[]"))
                val newObj = org.json.JSONObject(tripJson)
                val updated = org.json.JSONArray()
                updated.put(newObj)
                for (i in 0 until minOf(arr.length(), 99)) {
                    updated.put(arr.get(i))
                }
                prefs.edit().putString("trips", updated.toString()).apply()
            } catch (e: Exception) {
                Log.w(TAG, "Failed saving native trip log: ${e.message}")
            }
        }

        @JavascriptInterface
        fun getNativeTrips(): String {
            return getSharedPreferences("n160_trips", Context.MODE_PRIVATE).getString("trips", "[]") ?: "[]"
        }

        @JavascriptInterface
        fun clearNativeTrips() {
            getSharedPreferences("n160_trips", Context.MODE_PRIVATE).edit().remove("trips").apply()
        }

        @JavascriptInterface
        fun deleteNativeTrip(index: Int) {
            try {
                val prefs = getSharedPreferences("n160_trips", Context.MODE_PRIVATE)
                val arr = org.json.JSONArray(prefs.getString("trips", "[]"))
                val updated = org.json.JSONArray()
                for (i in 0 until arr.length()) {
                    if (i != index) updated.put(arr.get(i))
                }
                prefs.edit().putString("trips", updated.toString()).apply()
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun getLiveTripSnapshot(): String {
            return BajajBleService.instance?.getLiveTripSnapshotJson() ?: "{\"state\":\"IDLE\",\"isActive\":false}"
        }

        @JavascriptInterface
        fun getTelemetryState(): String {
            return BajajBleService.instance?.getTelemetryStateJson() ?: "{\"avgMileage\":45.0,\"fuelPrice\":165.0,\"fuelType\":\"Octane\",\"virtualOdoKm\":0,\"distSinceFullKm\":0,\"chainLastOdo\":0,\"oilLastOdo\":0,\"filterLastOdo\":0,\"fuelLogs\":[]}"
        }

        @JavascriptInterface
        fun setVirtualOdometer(odoKm: Double) {
            BajajBleService.instance?.setVirtualOdometer(odoKm)
        }

        @JavascriptInterface
        fun setBikeSettings(fuelPrice: Double, avgMileage: Double, autoCalibrate: Boolean) {
            BajajBleService.instance?.setBikeSettings(fuelPrice, avgMileage, autoCalibrate)
        }

        @JavascriptInterface
        fun setOilType(oilType: String, intervalKm: Int) {
            BajajBleService.instance?.setOilType(oilType, intervalKm)
        }

        @JavascriptInterface
        fun resetMaintenanceItem(itemKey: String, currentOdoKm: Double, lastServiceOdoKm: Double) {
            BajajBleService.instance?.resetMaintenanceItem(itemKey, currentOdoKm, lastServiceOdoKm)
        }

        @JavascriptInterface
        fun logFuelRefill(amountTaka: Double, liters: Double, fuelType: String, pricePerLiter: Double, fullTank: Boolean, odoOverrideKm: Double): String {
            return BajajBleService.instance?.logFuelRefill(amountTaka, liters, fuelType, pricePerLiter, fullTank, odoOverrideKm)
                ?: getTelemetryState()
        }

        @JavascriptInterface
        fun getPendingUnsyncedTrips(): String {
            return BajajBleService.instance?.getPendingUnsyncedTripsJson() ?: "[]"
        }

        @JavascriptInterface
        fun markTripSynced(tripId: String) {
            BajajBleService.instance?.markTripSynced(tripId)
        }

        @JavascriptInterface
        fun exportJsonBackup(filename: String, jsonContent: String) {
            runOnUiThread {
                try {
                    val safeName = filename.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                    val dir = java.io.File(cacheDir, "backup").apply { mkdirs() }
                    val file = java.io.File(dir, if (safeName.endsWith(".json")) safeName else "$safeName.json")
                    file.writeText(jsonContent, Charsets.UTF_8)
                    val uri = androidx.core.content.FileProvider.getUriForFile(
                        this@MainActivity,
                        "${packageName}.fileprovider",
                        file
                    )
                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                        type = "application/json"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(shareIntent, "Export Cluster Companion Backup"))
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Backup export failed: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun importNativeBackup(jsonContent: String) {
            BajajBleService.instance?.importBackupJson(jsonContent)
        }

        @JavascriptInterface
        fun openExternalUrl(url: String) {
            runOnUiThread {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun isAccessibilityServiceEnabled(): Boolean {
            val expectedComponentName = "${packageName}/${MapSearchAccessibilityService::class.java.canonicalName}"
            val enabledServicesSetting = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ) ?: return false
            val colonSplitter = TextUtils.SimpleStringSplitter(':')
            colonSplitter.setString(enabledServicesSetting)
            while (colonSplitter.hasNext()) {
                val componentName = colonSplitter.next()
                if (componentName.equals(expectedComponentName, ignoreCase = true) ||
                    componentName.contains("MapSearchAccessibilityService", ignoreCase = true)) {
                    return true
                }
            }
            return false
        }

        @JavascriptInterface
        fun openAccessibilitySettings() {
            runOnUiThread {
                try {
                    val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(intent)
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Open Settings -> Accessibility to enable", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun openGoogleMapsApp() {
            runOnUiThread {
                try {
                    // Arm accessibility service to automatically click the search bar when Google Maps appears
                    MapSearchAccessibilityService.triggerSearchFocus()

                    val launchIntent = packageManager.getLaunchIntentForPackage("com.google.android.apps.maps")
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        startActivity(launchIntent)
                    } else {
                        val mapIntent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0"))
                        mapIntent.setPackage("com.google.android.apps.maps")
                        mapIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                        if (mapIntent.resolveActivity(packageManager) != null) {
                            startActivity(mapIntent)
                        } else {
                            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.google.com")))
                        }
                    }
                } catch (e: Exception) {
                    Toast.makeText(this@MainActivity, "Opening Google Maps...", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun openGoogleMaps(destQuery: String) {
            if (destQuery.isBlank()) {
                openGoogleMapsApp()
                return
            }
            try {
                val gmmIntentUri = Uri.parse("google.navigation:q=" + Uri.encode(destQuery))
                val mapIntent = Intent(Intent.ACTION_VIEW, gmmIntentUri)
                mapIntent.setPackage("com.google.android.apps.maps")
                if (mapIntent.resolveActivity(packageManager) != null) {
                    startActivity(mapIntent)
                } else {
                    val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(destQuery)))
                    startActivity(browserIntent)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Opening Google Maps in browser...", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun openGoogleMapsCoords(lat: Double, lng: Double) {
            try {
                val gmmIntentUri = Uri.parse("google.navigation:q=$lat,$lng")
                val mapIntent = Intent(Intent.ACTION_VIEW, gmmIntentUri)
                mapIntent.setPackage("com.google.android.apps.maps")
                if (mapIntent.resolveActivity(packageManager) != null) {
                    startActivity(mapIntent)
                } else {
                    val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$lat,$lng"))
                    startActivity(browserIntent)
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Opening Google Maps...", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun setSystemBarTheme(isDark: Boolean) {
            runOnUiThread {
                try {
                    val color = if (isDark) android.graphics.Color.BLACK else android.graphics.Color.parseColor("#F7F5F0")
                    window.statusBarColor = color
                    window.navigationBarColor = color
                    rootLayout?.setBackgroundColor(color)
                    val insetsController = WindowCompat.getInsetsController(window, window.decorView)
                    insetsController.isAppearanceLightStatusBars = !isDark
                    insetsController.isAppearanceLightNavigationBars = !isDark
                } catch (e: Exception) {
                    Log.w(TAG, "setSystemBarTheme error", e)
                }
            }
        }

        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        @JavascriptInterface
        fun getAppVersionName(): String {
            return if (::updateManager.isInitialized) updateManager.getCurrentVersionName() else "1.3.7"
        }

        @JavascriptInterface
        fun getAppVersionCode(): Int {
            return if (::updateManager.isInitialized) updateManager.getCurrentVersionCode() else 11
        }

        @JavascriptInterface
        fun checkForUpdate(isManual: Boolean) {
            if (!::updateManager.isInitialized) return
            updateManager.checkForUpdate(isManualCheck = isManual) { result ->
                when (result) {
                    is AppUpdateManager.UpdateCheckResult.Available -> {
                        val cleanNotes = result.info.releaseNotes.replace("'", "\\'").replace("\n", " ")
                        val js = "if (window.onUpdateCheckResult) { window.onUpdateCheckResult('AVAILABLE', JSON.stringify({versionName: '${result.info.versionName}', versionCode: ${result.info.versionCode}, releaseNotes: '$cleanNotes', apkUrl: '${result.info.apkUrl}'})); }"
                        webView.post { webView.evaluateJavascript(js, null) }
                    }
                    is AppUpdateManager.UpdateCheckResult.Latest -> {
                        val js = "if (window.onUpdateCheckResult) { window.onUpdateCheckResult('LATEST', JSON.stringify({versionName: '${result.currentName}', versionCode: ${result.currentCode}})); }"
                        webView.post { webView.evaluateJavascript(js, null) }
                    }
                    is AppUpdateManager.UpdateCheckResult.Error -> {
                        val cleanErr = result.error.replace("'", "\\'").replace("\n", " ")
                        val js = "if (window.onUpdateCheckResult) { window.onUpdateCheckResult('ERROR', JSON.stringify({error: '$cleanErr'})); }"
                        webView.post { webView.evaluateJavascript(js, null) }
                    }
                }
            }
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(apkUrl: String) {
            if (!::updateManager.isInitialized) return
            runOnUiThread {
                Toast.makeText(this@MainActivity, "Downloading Pulsar N160 update...", Toast.LENGTH_SHORT).show()
                updateManager.downloadAndInstallUpdate(
                    apkUrl = apkUrl,
                    onProgress = { progress, currentBytes, totalBytes ->
                        val js = "if (window.onUpdateDownloadProgress) { window.onUpdateDownloadProgress($progress, $currentBytes, $totalBytes); }"
                        webView.post { webView.evaluateJavascript(js, null) }
                    },
                    onError = { errorMsg ->
                        val cleanErr = errorMsg.replace("'", "\\'").replace("\n", " ")
                        val js = "if (window.onUpdateDownloadError) { window.onUpdateDownloadError('$cleanErr'); }"
                        webView.post {
                            webView.evaluateJavascript(js, null)
                            Toast.makeText(this@MainActivity, errorMsg, Toast.LENGTH_LONG).show()
                        }
                    }
                )
            }
        }
        @JavascriptInterface
        fun launchCameraScan(docKey: String, side: String) {
            runOnUiThread {
                if (ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    ActivityCompat.requestPermissions(this@MainActivity, arrayOf(Manifest.permission.CAMERA), PERMISSION_REQUEST_CODE)
                    return@runOnUiThread
                }
                try {
                    pendingCameraDocKey = docKey
                    pendingCameraSide = side
                    val photoFile = File(cacheDir, "direct_scan_temp.jpg")
                    if (photoFile.exists()) photoFile.delete()
                    photoFile.createNewFile()

                    directCameraTempUri = FileProvider.getUriForFile(
                        this@MainActivity,
                        "${applicationContext.packageName}.fileprovider",
                        photoFile
                    )

                    val cameraIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                        putExtra(MediaStore.EXTRA_OUTPUT, directCameraTempUri)
                        clipData = ClipData.newRawUri("direct_scan_photo", directCameraTempUri)
                        addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }

                    val resolved = packageManager.queryIntentActivities(cameraIntent, PackageManager.MATCH_DEFAULT_ONLY)
                    for (r in resolved) {
                        grantUriPermission(r.activityInfo.packageName, directCameraTempUri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }

                    directCameraLauncher.launch(cameraIntent)
                } catch (e: Exception) {
                    Log.e(TAG, "Error launching direct camera scan", e)
                    Toast.makeText(this@MainActivity, "Unable to start camera: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun saveImageToGallery(base64Data: String, filename: String) {
            runOnUiThread {
                try {
                    val cleanBase64 = if (base64Data.contains(",")) {
                        base64Data.substringAfter(",")
                    } else {
                        base64Data
                    }
                    val imageBytes = android.util.Base64.decode(cleanBase64, android.util.Base64.DEFAULT)
                    val safeName = filename.replace(Regex("[^a-zA-Z0-9_-]"), "_") + "_" + System.currentTimeMillis() + ".png"

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val values = ContentValues().apply {
                            put(MediaStore.Images.Media.DISPLAY_NAME, safeName)
                            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/PulsarN160")
                            put(MediaStore.Images.Media.IS_PENDING, 1)
                        }
                        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                        if (uri != null) {
                            contentResolver.openOutputStream(uri).use { out ->
                                out?.write(imageBytes)
                            }
                            values.clear()
                            values.put(MediaStore.Images.Media.IS_PENDING, 0)
                            contentResolver.update(uri, values, null, null)
                            Toast.makeText(this@MainActivity, "Saved to Gallery (Pictures/PulsarN160)!", Toast.LENGTH_LONG).show()
                        } else {
                            Toast.makeText(this@MainActivity, "Failed to create gallery entry", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        val picturesDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES)
                        val appDir = File(picturesDir, "PulsarN160").apply { if (!exists()) mkdirs() }
                        val file = File(appDir, safeName)
                        file.outputStream().use { it.write(imageBytes) }
                        val scanIntent = Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).apply {
                            data = Uri.fromFile(file)
                        }
                        sendBroadcast(scanIntent)
                        Toast.makeText(this@MainActivity, "Saved to Gallery (Pictures/PulsarN160)!", Toast.LENGTH_LONG).show()
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Error saving to gallery", e)
                    Toast.makeText(this@MainActivity, "Error saving image: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
