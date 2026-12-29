package com.example.n160

import android.Manifest
import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.BluetoothAdapter
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.*
import android.provider.ContactsContract
import android.telephony.TelephonyManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

@SuppressLint("MissingPermission")
class BajajBleService : Service() {

    companion object {
        private const val TAG = "BajajBleService"
        const val CHANNEL_ID = "n160_ugp_service_v10"
        const val NOTIFICATION_ID = 2026

        const val ACTION_START = "com.example.n160.action.START"
        const val ACTION_STOP = "com.example.n160.action.STOP"

        @Volatile
        var instance: BajajBleService? = null
            private set
    }

    private val binder = LocalBinder()
    private var wakeLock: PowerManager.WakeLock? = null
    lateinit var bleManager: BajajBleManager
        private set

    private var batteryReceiver: BroadcastReceiver? = null
    private var phoneStateReceiver: BroadcastReceiver? = null
    private var bluetoothStateReceiver: BroadcastReceiver? = null
    var currentBatteryPct: Int = 85
        private set

    interface TripMetricsListener {
        fun onLiveTripMetrics(isActive: Boolean, distMeters: Double, currentSpeedKmh: Float, topSpeedKmh: Float, elapsedSec: Long)
        fun onGpsLocationUpdate(lat: Double, lng: Double, speedKmh: Float, accuracy: Float)
    }

    var tripListener: TripMetricsListener? = null
    private var locationManager: LocationManager? = null
    private var tripLocationListener: LocationListener? = null
    private var tripActive = false
    private var tripStartTimeMs = 0L
    private var tripDistanceMeters = 0.0
    private var tripTopSpeedKmh = 0f
    private var tripLastSpeedKmh = 0f
    private var lastTripLocation: Location? = null
    private var lastRoutePointLocation: Location? = null
    private val tripRoutePoints = mutableListOf<Pair<Double, Double>>()

    inner class LocalBinder : Binder() {
        fun getService(): BajajBleService = this@BajajBleService
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "BajajBleService onCreate: Initializing persistent background BLE manager")

        bleManager = BajajBleManager.getInstance(applicationContext)

        // Acquire partial wakelock so CPU does not sleep during background navigation
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        wakeLock = powerManager?.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "PulsarN160:BleWakeLock"
        )?.apply {
            setReferenceCounted(false)
            acquire(24 * 60 * 60 * 1000L) // up to 24 hours while service runs
        }

        registerBatteryMonitor()
        registerPhoneStateMonitor()
        registerBluetoothStateMonitor()
        createNotificationChannel()
        startInForeground("Cluster Companion", "Service active")
        bleManager.startPocketAutoConnect()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForegroundService()
                return START_NOT_STICKY
            }
        }
        bleManager.startPocketAutoConnect()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder {
        return binder
    }

    private fun registerBatteryMonitor() {
        batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                    val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                    val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                    if (level >= 0 && scale > 0) {
                        currentBatteryPct = (level * 100) / scale
                        bleManager.updateBatteryLevel(currentBatteryPct)
                    }
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
        registerReceiver(batteryReceiver, filter)
    }

    private fun registerPhoneStateMonitor() {
        phoneStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
                val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
                @Suppress("DEPRECATION")
                val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER) ?: ""
                when (stateStr) {
                    TelephonyManager.EXTRA_STATE_RINGING -> {
                        val contactName = resolveContactName(incomingNumber)
                        bleManager.onPhoneCallStateChanged(1, contactName, incomingNumber)
                    }
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                        val contactName = resolveContactName(incomingNumber)
                        bleManager.onPhoneCallStateChanged(3, contactName, incomingNumber)
                    }
                    TelephonyManager.EXTRA_STATE_IDLE -> {
                        bleManager.endCall()
                    }
                }
            }
        }
        val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(phoneStateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(phoneStateReceiver, filter)
        }
    }

    private fun registerBluetoothStateMonitor() {
        bluetoothStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_ON) {
                        bleManager.startPocketAutoConnect()
                    }
                }
            }
        }
        val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(bluetoothStateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(bluetoothStateReceiver, filter)
        }
    }

    private fun resolveContactName(phoneNumber: String): String {
        if (phoneNumber.isBlank()) return ""
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return ""
        }
        return try {
            val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber))
            contentResolver.query(uri, arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) ?: "" else ""
            } ?: ""
        } catch (e: Exception) {
            Log.w(TAG, "Contact lookup failed: ${e.message}")
            ""
        }
    }

    fun startTrip() {
        if (tripActive) return
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            Log.w(TAG, "Cannot start native GPS trip: Location permission not granted")
            return
        }
        tripActive = true
        tripStartTimeMs = System.currentTimeMillis()
        tripDistanceMeters = 0.0
        tripTopSpeedKmh = 0f
        tripLastSpeedKmh = 0f
        lastTripLocation = null
        lastRoutePointLocation = null
        synchronized(tripRoutePoints) { tripRoutePoints.clear() }

        // Upgrade foreground service to include LOCATION type on Android 10+/14+ so GPS is never throttled in background
        startInForeground("Cluster Companion", if (bleManager.isConnected) "Ride active • ${bleManager.connectedName}" else "GPS Ride Tracker active")

        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (!tripActive) return
                if (location.hasAccuracy() && location.accuracy > 100f) return

                var speedKmh = if (location.hasSpeed()) location.speed * 3.6f else 0f
                val prev = lastTripLocation
                if (prev != null) {
                    val deltaMeters = prev.distanceTo(location).toDouble()
                    val dtSec = ((location.time - prev.time).coerceAtLeast(1L)) / 1000.0
                    val impliedKmh = ((deltaMeters / dtSec) * 3.6).toFloat()
                    if (deltaMeters >= 1.5 && impliedKmh <= 250f) {
                        tripDistanceMeters += deltaMeters
                        lastTripLocation = location
                        if (speedKmh <= 0.5f && dtSec > 0.2) {
                            speedKmh = impliedKmh
                        }
                    }
                } else {
                    lastTripLocation = location
                }
                val prevRoute = lastRoutePointLocation
                if (prevRoute == null || prevRoute.distanceTo(location) >= 15f) {
                    synchronized(tripRoutePoints) {
                        if (tripRoutePoints.size < 2000) {
                            tripRoutePoints.add(Pair(location.latitude, location.longitude))
                            lastRoutePointLocation = location
                        }
                    }
                }
                if (speedKmh > 250f || speedKmh < 0f || speedKmh.isNaN()) speedKmh = 0f
                tripLastSpeedKmh = speedKmh
                if (speedKmh > tripTopSpeedKmh) {
                    tripTopSpeedKmh = speedKmh
                }
                val elapsedSec = ((System.currentTimeMillis() - tripStartTimeMs) / 1000L).coerceAtLeast(0L)
                tripListener?.onLiveTripMetrics(true, tripDistanceMeters, speedKmh, tripTopSpeedKmh, elapsedSec)
            }

            override fun onProviderDisabled(provider: String) {}
            override fun onProviderEnabled(provider: String) {}
        }
        tripLocationListener = listener

        try {
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            } else if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 2000L, 0f, listener, Looper.getMainLooper())
            }
            Log.i(TAG, "Native background GPS trip logger started")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to request location updates", e)
        }
    }

    fun getLiveTripSnapshotJson(): String {
        val elapsedSec = if (tripStartTimeMs > 0L) ((System.currentTimeMillis() - tripStartTimeMs) / 1000L).coerceAtLeast(0L) else 0L
        return "{\"isActive\":$tripActive,\"distMeters\":$tripDistanceMeters,\"currentSpeedKmh\":$tripLastSpeedKmh,\"topSpeedKmh\":$tripTopSpeedKmh,\"elapsedSec\":$elapsedSec}"
    }

    private fun buildRouteJsonArray(): String {
        synchronized(tripRoutePoints) {
            if (tripRoutePoints.isEmpty()) return "[]"
            val sb = StringBuilder("[")
            for (i in tripRoutePoints.indices) {
                if (i > 0) sb.append(',')
                val p = tripRoutePoints[i]
                sb.append('[').append(p.first).append(',').append(p.second).append(']')
            }
            sb.append(']')
            return sb.toString()
        }
    }

    fun stopTrip(): String {
        val elapsedSec = if (tripStartTimeMs > 0L) ((System.currentTimeMillis() - tripStartTimeMs) / 1000L).coerceAtLeast(0L) else 0L
        val routeJson = buildRouteJsonArray()
        val summary = "{\"distMeters\":$tripDistanceMeters,\"topSpeedKmh\":$tripTopSpeedKmh,\"elapsedSec\":$elapsedSec,\"route\":$routeJson}"
        if (!tripActive) return summary
        tripActive = false
        try {
            tripLocationListener?.let { locationManager?.removeUpdates(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Error removing location updates: ${e.message}")
        }
        tripLocationListener = null
        lastTripLocation = null
        lastRoutePointLocation = null
        startInForeground("Cluster Companion", if (bleManager.isConnected) "Connected to ${bleManager.connectedName}" else "Service active")
        Log.i(TAG, "Native background GPS trip logger stopped (dist=${tripDistanceMeters}m, top=${tripTopSpeedKmh}km/h)")
        return summary
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java)
            try {
                manager?.deleteNotificationChannel("n160_ugp_service_v4")
                manager?.deleteNotificationChannel("bajaj_ble_channel")
            } catch (_: Exception) {}

            val channel = NotificationChannel(
                CHANNEL_ID,
                "N160 UGP Bluetooth & Navigation Link",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the motorcycle instrument cluster connected and streaming Turn-by-Turn signals in the background"
                setShowBadge(false)
            }
            manager?.createNotificationChannel(channel)
        }
    }

    fun startInForeground(title: String, message: String) {
        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val largeIconBitmap = BitmapFactory.decodeResource(resources, R.drawable.ic_notification_large)

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(largeIconBitmap)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
                         ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val svcType = if (hasLoc && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            }
            startForeground(
                NOTIFICATION_ID,
                notification,
                svcType
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    fun updateNotification(title: String, message: String) {
        val notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        val notificationIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            notificationIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val largeIconBitmap = BitmapFactory.decodeResource(resources, R.drawable.ic_notification_large)

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(title)
            .setContentText(message)
            .setSmallIcon(R.drawable.ic_notification)
            .setLargeIcon(largeIconBitmap)
            .setOngoing(true)
            .setContentIntent(pendingIntent)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        notificationManager?.notify(NOTIFICATION_ID, notification)
    }

    private fun stopForegroundService() {
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (e: Exception) {
            Log.e(TAG, "Error stopping foreground", e)
        }
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        instance = null
        try {
            batteryReceiver?.let { unregisterReceiver(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering battery receiver", e)
        }
        try {
            phoneStateReceiver?.let { unregisterReceiver(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering phone state receiver", e)
        }
        try {
            bluetoothStateReceiver?.let { unregisterReceiver(it) }
        } catch (e: Exception) {
            Log.e(TAG, "Error unregistering bluetooth state receiver", e)
        }
        stopTrip()
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error releasing wakelock", e)
        }
        bleManager.cleanup()
        Log.i(TAG, "BajajBleService onDestroy")
    }
}
