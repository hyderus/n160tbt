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

import java.text.SimpleDateFormat
import java.util.*

@SuppressLint("MissingPermission")
class BajajBleService : Service(), BajajBleManager.BleListener {

    enum class TripState { IDLE, TRACKING, PAUSED }

    interface TripMetricsListener {
        fun onLiveTripMetrics(snapshotJson: String)
        fun onTripFinalized(tripJson: String)
    }

    var tripListener: TripMetricsListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var locationManager: LocationManager? = null
    private var tripLocationListener: LocationListener? = null

    @Volatile
    private var tripState = TripState.IDLE
    private var tripStartTimeMs = 0L
    private var tripDistanceMeters = 0.0
    private var tripMovingSeconds = 0L
    private var tripTopSpeedKmh = 0f
    private var tripLastSpeedKmh = 0f
    private var lastValidSpeedKmh = 0f
    private var lastValidSpeedTimeMs = 0L
    private val recentSpeeds = ArrayDeque<Float>(3)
    private var consecutiveAboveTopCount = 0
    private var lastTripLocation: Location? = null
    private var lastRoutePointLocation: Location? = null
    private val tripRoutePoints = mutableListOf<Pair<Double, Double>>()
    private var pauseGraceRunnable: Runnable? = null
    private var maintenanceAlertRunnable: Runnable? = null

    companion object {
        private const val TAG = "BajajBleService"
        const val CHANNEL_ID = "n160_ugp_service_v10"
        const val NOTIFICATION_ID = 2026

        const val ACTION_START = "com.example.n160.action.START"
        const val ACTION_STOP = "com.example.n160.action.STOP"
        private const val PAUSE_GRACE_MS = 4 * 60 * 1000L // 4 minutes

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

    inner class LocalBinder : Binder() {
        fun getService(): BajajBleService = this@BajajBleService
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        Log.i(TAG, "BajajBleService onCreate: Initializing persistent background BLE manager")

        bleManager = BajajBleManager.getInstance(applicationContext)
        bleManager.addListener(this)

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

    // =========================================================================
    // BleListener: 3-State Auto-Start / Pause-Grace / Finalize + Maintenance Flash
    // =========================================================================
    override fun onDeviceDiscovered(name: String, address: String, rssi: Int) {}
    override fun onStatusUpdate(status: String) {}
    override fun onError(message: String) {}
    override fun onHeartbeatTick(batteryPct: Int, batteryBars: Int, counter: Int) {}
    override fun onTelemetryReceived(speed: Int, rpm: Int, gear: Int, fuelPct: Int, odoKm: Long) {}

    override fun onConnected(name: String, address: String) {
        pauseGraceRunnable?.let { mainHandler.removeCallbacks(it) }
        pauseGraceRunnable = null

        if (tripState == TripState.PAUSED) {
            Log.i(TAG, "BLE reconnected within grace period -> Resuming paused trip!")
            startOrResumeTrip()
        } else if (tripState == TripState.IDLE) {
            Log.i(TAG, "BLE connected -> Starting new trip automatically")
            startOrResumeTrip()
        }

        // Wait 4s after STATE_CONNECTED for cluster needle/LCD boot sequence, then check maintenance
        maintenanceAlertRunnable?.let { mainHandler.removeCallbacks(it) }
        val alertTask = Runnable { checkAndFlashMaintenanceAlert() }
        maintenanceAlertRunnable = alertTask
        mainHandler.postDelayed(alertTask, 4000L)
    }

    override fun onDisconnected(address: String) {
        maintenanceAlertRunnable?.let { mainHandler.removeCallbacks(it) }
        maintenanceAlertRunnable = null

        if (tripState == TripState.TRACKING) {
            pauseTripForGracePeriod()
        }
    }

    private fun pauseTripForGracePeriod() {
        tripState = TripState.PAUSED
        stopLocationUpdatesOnly()
        tripLastSpeedKmh = 0f
        startInForeground("Cluster Companion", "Ride paused (4m grace)...")
        tripListener?.onLiveTripMetrics(getLiveTripSnapshotJson())

        pauseGraceRunnable?.let { mainHandler.removeCallbacks(it) }
        val finalizeTask = Runnable {
            pauseGraceRunnable = null
            if (tripState == TripState.PAUSED) {
                finalizeTrip(isManual = false)
            }
        }
        pauseGraceRunnable = finalizeTask
        mainHandler.postDelayed(finalizeTask, PAUSE_GRACE_MS)
        Log.i(TAG, "Trip paused on disconnect; 4-minute grace timer started")
    }

    fun startTrip() {
        startOrResumeTrip()
    }

    private fun startOrResumeTrip() {
        val hasFine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val hasCoarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) {
            Log.w(TAG, "Cannot start native GPS trip: Location permission not granted")
            return
        }

        if (tripState == TripState.IDLE) {
            tripStartTimeMs = System.currentTimeMillis()
            tripDistanceMeters = 0.0
            tripMovingSeconds = 0L
            tripTopSpeedKmh = 0f
            tripLastSpeedKmh = 0f
            lastValidSpeedKmh = 0f
            lastValidSpeedTimeMs = 0L
            recentSpeeds.clear()
            consecutiveAboveTopCount = 0
            lastTripLocation = null
            lastRoutePointLocation = null
            synchronized(tripRoutePoints) { tripRoutePoints.clear() }
        } else if (tripState == TripState.TRACKING) {
            return
        }

        tripState = TripState.TRACKING
        // Reset lastTripLocation on resume so walking distance while disconnected is never added
        lastTripLocation = null
        lastValidSpeedTimeMs = 0L

        startInForeground("Cluster Companion", if (bleManager.isConnected) "Ride active • ${bleManager.connectedName}" else "GPS Ride Tracker active")

        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (tripState != TripState.TRACKING) return
                // Noise filter: drop fixes with accuracy > 25m
                if (location.hasAccuracy() && location.accuracy > 25f) return

                val nowMs = System.currentTimeMillis()
                val prev = lastTripLocation
                val dtSec = if (prev != null) ((location.time - prev.time).coerceAtLeast(500L)) / 1000.0 else 1.0

                var speedKmh = if (location.hasSpeed()) {
                    location.speed * 3.6f
                } else if (prev != null) {
                    ((prev.distanceTo(location) / dtSec) * 3.6).toFloat()
                } else {
                    0f
                }

                // Stationary threshold < 2.5 km/h
                if (speedKmh < 2.5f || speedKmh.isNaN()) speedKmh = 0f

                // Acceleration spike rejection (> 15 km/h per second)
                if (lastValidSpeedTimeMs > 0L) {
                    val speedDt = ((nowMs - lastValidSpeedTimeMs).coerceAtLeast(500L)) / 1000.0
                    if (kotlin.math.abs(speedKmh - lastValidSpeedKmh) / speedDt > 15.0) {
                        return
                    }
                }
                if (speedKmh > 220f) return

                lastValidSpeedKmh = speedKmh
                lastValidSpeedTimeMs = nowMs
                tripLastSpeedKmh = speedKmh

                // Accumulate meter-accurate distance & moving time when moving
                if (speedKmh >= 2.5f) {
                    tripMovingSeconds += dtSec.toLong().coerceIn(1L, 5L)
                    if (prev != null) {
                        val deltaMeters = prev.distanceTo(location).toDouble()
                        val impliedKmh = (deltaMeters / dtSec) * 3.6
                        if (deltaMeters >= 1.0 && impliedKmh <= 220.0) {
                            tripDistanceMeters += deltaMeters
                            lastTripLocation = location
                        }
                    } else {
                        lastTripLocation = location
                    }
                } else {
                    lastTripLocation = location
                }

                // Anti-glitch Top Speed: 3-sample rolling average & 2 consecutive readings above current top
                if (speedKmh >= 2.5f) {
                    if (recentSpeeds.size >= 3) recentSpeeds.removeFirst()
                    recentSpeeds.addLast(speedKmh)
                    val rollingAvg = recentSpeeds.sum() / recentSpeeds.size
                    if (speedKmh > tripTopSpeedKmh) {
                        consecutiveAboveTopCount++
                        if (consecutiveAboveTopCount >= 2 && rollingAvg > tripTopSpeedKmh) {
                            tripTopSpeedKmh = rollingAvg
                        }
                    } else {
                        consecutiveAboveTopCount = 0
                    }
                } else {
                    consecutiveAboveTopCount = 0
                }

                // Tighter route breadcrumbs (>= 10m spacing) for meter-level GPS tracing
                val prevRoute = lastRoutePointLocation
                if (prevRoute == null || prevRoute.distanceTo(location) >= 10f) {
                    synchronized(tripRoutePoints) {
                        if (tripRoutePoints.size < 3000) {
                            tripRoutePoints.add(Pair(location.latitude, location.longitude))
                            lastRoutePointLocation = location
                        }
                    }
                }

                tripListener?.onLiveTripMetrics(getLiveTripSnapshotJson())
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
            tripListener?.onLiveTripMetrics(getLiveTripSnapshotJson())
            Log.i(TAG, "Native background GPS trip logger active (state=$tripState)")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to request location updates", e)
        }
    }

    private fun stopLocationUpdatesOnly() {
        try {
            tripLocationListener?.let { locationManager?.removeUpdates(it) }
        } catch (e: Exception) {
            Log.w(TAG, "Error removing location updates: ${e.message}")
        }
        tripLocationListener = null
    }

    private fun getPrefs(): SharedPreferences = getSharedPreferences("n160_prefs", Context.MODE_PRIVATE)

    fun getLiveTripSnapshotJson(): String {
        val elapsedSec = if (tripStartTimeMs > 0L && tripState != TripState.IDLE) {
            ((System.currentTimeMillis() - tripStartTimeMs) / 1000L).coerceAtLeast(0L)
        } else 0L
        val prefs = getPrefs()
        val avgMileage = prefs.getFloat("avg_mileage", 45.0f).toDouble().coerceAtLeast(5.0)
        val fuelPrice = prefs.getFloat("fuel_price", 165.0f).toDouble().coerceAtLeast(1.0)
        val distKm = tripDistanceMeters / 1000.0
        val fuelUsedL = distKm / avgMileage
        val costTaka = fuelUsedL * fuelPrice
        val movingAvgKmh = if (tripMovingSeconds > 0L) distKm / (tripMovingSeconds / 3600.0) else 0.0
        val isActive = (tripState == TripState.TRACKING || tripState == TripState.PAUSED)
        return "{\"state\":\"${tripState.name}\",\"isActive\":$isActive,\"distMeters\":$tripDistanceMeters,\"currentSpeedKmh\":$tripLastSpeedKmh,\"topSpeedKmh\":$tripTopSpeedKmh,\"movingAvgKmh\":$movingAvgKmh,\"movingSec\":$tripMovingSeconds,\"elapsedSec\":$elapsedSec,\"fuelUsedL\":$fuelUsedL,\"costTaka\":$costTaka}"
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
        return finalizeTrip(isManual = true)
    }

    private fun finalizeTrip(isManual: Boolean): String {
        pauseGraceRunnable?.let { mainHandler.removeCallbacks(it) }
        pauseGraceRunnable = null
        stopLocationUpdatesOnly()

        if (tripState == TripState.IDLE) {
            return "{\"discarded\":true}"
        }

        val elapsedSec = if (tripStartTimeMs > 0L) ((System.currentTimeMillis() - tripStartTimeMs) / 1000L).coerceAtLeast(0L) else 0L
        val distKm = tripDistanceMeters / 1000.0
        val routeJson = buildRouteJsonArray()

        // Ghost-trip filter: discard if < 0.2 km or < 60s (unless manual stop with >= 50m & >= 10s)
        val isGhost = if (isManual) {
            (tripDistanceMeters < 50.0 && elapsedSec < 10L)
        } else {
            (tripDistanceMeters < 200.0 || elapsedSec < 60L)
        }

        tripState = TripState.IDLE
        lastTripLocation = null
        lastRoutePointLocation = null
        startInForeground("Cluster Companion", if (bleManager.isConnected) "Connected to ${bleManager.connectedName}" else "Service active")

        if (isGhost) {
            Log.i(TAG, "Discarded ghost trip (dist=${tripDistanceMeters}m, elapsed=${elapsedSec}s)")
            tripListener?.onLiveTripMetrics(getLiveTripSnapshotJson())
            return "{\"discarded\":true}"
        }

        val prefs = getPrefs()
        val avgMileage = prefs.getFloat("avg_mileage", 45.0f).toDouble().coerceAtLeast(5.0)
        val fuelPrice = prefs.getFloat("fuel_price", 165.0f).toDouble().coerceAtLeast(1.0)
        val fuelUsedL = distKm / avgMileage
        val costTaka = fuelUsedL * fuelPrice
        val effMovingSec = if (tripMovingSeconds > 0L) tripMovingSeconds else elapsedSec
        val movingAvgKmh = if (effMovingSec > 0L) distKm / (effMovingSec / 3600.0) else 0.0

        // Update virtual odometer & distance since last full tank
        val newOdo = prefs.getFloat("virtual_odo_km", 0f).toDouble() + distKm
        val newSinceFull = prefs.getFloat("dist_since_full_km", 0f).toDouble() + distKm
        prefs.edit()
            .putFloat("virtual_odo_km", newOdo.toFloat())
            .putFloat("dist_since_full_km", newSinceFull.toFloat())
            .apply()

        val now = Date()
        val startDate = if (tripStartTimeMs > 0L) Date(tripStartTimeMs) else now
        val startStr = SimpleDateFormat("d MMM, h:mm a", Locale.US).format(startDate)
        val endStr = SimpleDateFormat("h:mm a", Locale.US).format(now)
        val dateStr = "$startStr - $endStr"
        val mins = elapsedSec / 60
        val secs = elapsedSec % 60
        val durStr = if (mins > 0) "${mins}m ${secs}s" else "${secs}s"
        val distMetersRounded = kotlin.math.round(tripDistanceMeters).toLong()
        val distStr = if (distMetersRounded < 1000L) {
            "$distMetersRounded m"
        } else {
            String.format(Locale.US, "%.2f km", distKm)
        }
        val topStr = "${kotlin.math.round(tripTopSpeedKmh).toInt()} km/h"
        val avgStr = "${kotlin.math.round(movingAvgKmh).toInt()} km/h"
        val fuelStr = String.format(Locale.US, "%.3f L", fuelUsedL)
        val costStr = "৳${String.format(Locale.US, "%.1f", costTaka)}"

        val tripId = "trip_${now.time}"
        val tripJson = "{\"id\":\"$tripId\",\"synced\":false,\"date\":\"$dateStr\",\"timestamp\":${now.time},\"distance\":\"$distStr\",\"distMeters\":$tripDistanceMeters,\"distKm\":$distKm,\"duration\":\"$durStr\",\"elapsedSec\":$elapsedSec,\"topSpeed\":\"$topStr\",\"avgSpeed\":\"$avgStr\",\"fuelUsedL\":$fuelUsedL,\"fuelStr\":\"$fuelStr\",\"costTaka\":$costTaka,\"costStr\":\"$costStr\",\"route\":$routeJson}"

        try {
            val tripPrefs = getSharedPreferences("n160_trips", Context.MODE_PRIVATE)
            val arr = org.json.JSONArray(tripPrefs.getString("trips", "[]"))
            val updated = org.json.JSONArray()
            updated.put(org.json.JSONObject(tripJson))
            for (i in 0 until minOf(arr.length(), 99)) {
                updated.put(arr.get(i))
            }
            tripPrefs.edit().putString("trips", updated.toString()).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Error persisting finalized trip: ${e.message}")
        }

        tripListener?.onLiveTripMetrics(getLiveTripSnapshotJson())
        tripListener?.onTripFinalized(tripJson)
        Log.i(TAG, "Finalized trip: $distStr in $durStr, movingAvg=$avgStr, top=$topStr, cost=$costStr")
        return tripJson
    }

    private fun checkAndFlashMaintenanceAlert() {
        if (!bleManager.isConnected) return
        val prefs = getPrefs()
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        if (prefs.getString("last_maint_alert_date", "") == today) return

        val odo = prefs.getFloat("virtual_odo_km", 0f).toDouble()
        if (odo <= 0.0) return

        val chainDue = (odo - prefs.getFloat("chain_last_odo", 0f)) >= 450.0
        val oilInterval = prefs.getInt("oil_interval_km", 2500)
        val oilWarn = when (oilInterval) {
            1500 -> 1350.0
            4000 -> 3800.0
            else -> 2350.0
        }
        val oilDue = (odo - prefs.getFloat("oil_last_odo", 0f)) >= oilWarn
        val filterDue = (odo - prefs.getFloat("filter_last_odo", 0f)) >= 5800.0

        val alertMsg = when {
            oilDue -> "OIL CHANGE DUE"
            chainDue -> "LUBE CHAIN DUE"
            filterDue -> "SERVICE CHECK"
            else -> null
        } ?: return

        bleManager.sendNotificationAlert(1, alertMsg)
        prefs.edit().putString("last_maint_alert_date", today).apply()
        Log.i(TAG, "Sent once-daily maintenance startup alert: $alertMsg")
    }

    fun getTelemetryStateJson(): String {
        val prefs = getPrefs()
        val avgMileage = prefs.getFloat("avg_mileage", 45.0f)
        val fuelPrice = prefs.getFloat("fuel_price", 165.0f)
        val fuelType = prefs.getString("fuel_type", "Octane") ?: "Octane"
        val odo = prefs.getFloat("virtual_odo_km", 0f)
        val sinceFull = prefs.getFloat("dist_since_full_km", 0f)
        val chainLast = prefs.getFloat("chain_last_odo", odo)
        val oilLast = prefs.getFloat("oil_last_odo", odo)
        val oilType = prefs.getString("oil_type", "Semi") ?: "Semi"
        val oilIntervalKm = prefs.getInt("oil_interval_km", 2500)
        val filterLast = prefs.getFloat("filter_last_odo", odo)
        val fuelLogs = prefs.getString("fuel_logs", "[]") ?: "[]"
        return "{\"avgMileage\":$avgMileage,\"fuelPrice\":$fuelPrice,\"fuelType\":\"$fuelType\",\"virtualOdoKm\":$odo,\"distSinceFullKm\":$sinceFull,\"chainLastOdo\":$chainLast,\"oilLastOdo\":$oilLast,\"oilType\":\"$oilType\",\"oilIntervalKm\":$oilIntervalKm,\"filterLastOdo\":$filterLast,\"fuelLogs\":$fuelLogs}"
    }

    fun setBikeSettings(fuelPrice: Double, avgMileage: Double, autoCalibrate: Boolean) {
        getPrefs().edit()
            .putFloat("fuel_price", fuelPrice.coerceAtLeast(1.0).toFloat())
            .putFloat("avg_mileage", avgMileage.coerceIn(5.0, 120.0).toFloat())
            .putBoolean("auto_calibrate", autoCalibrate)
            .apply()
    }

    fun setVirtualOdometer(odoKm: Double) {
        val prefs = getPrefs()
        val oldOdo = prefs.getFloat("virtual_odo_km", -1f)
        val edit = prefs.edit().putFloat("virtual_odo_km", odoKm.toFloat())
        if (oldOdo < 0f) {
            edit.putFloat("chain_last_odo", odoKm.toFloat())
            edit.putFloat("oil_last_odo", odoKm.toFloat())
            edit.putFloat("filter_last_odo", odoKm.toFloat())
        }
        edit.apply()
    }

    fun setOilType(oilType: String, intervalKm: Int) {
        val validInterval = when (intervalKm) {
            1500, 2500, 4000 -> intervalKm
            else -> 2500
        }
        getPrefs().edit()
            .putString("oil_type", oilType)
            .putInt("oil_interval_km", validInterval)
            .apply()
    }

    fun resetMaintenanceItem(itemKey: String, currentOdoKm: Double, lastServiceOdoKm: Double) {
        val prefs = getPrefs()
        val odo = if (currentOdoKm >= 0.0) currentOdoKm.toFloat() else prefs.getFloat("virtual_odo_km", 0f)
        val lastSvc = if (lastServiceOdoKm >= 0.0) lastServiceOdoKm.toFloat() else odo
        val key = when (itemKey) {
            "chain" -> "chain_last_odo"
            "oil" -> "oil_last_odo"
            "filter" -> "filter_last_odo"
            else -> return
        }
        prefs.edit()
            .putFloat("virtual_odo_km", odo)
            .putFloat(key, lastSvc)
            .apply()
    }

    fun logFuelRefill(amountTaka: Double, liters: Double, fuelType: String, pricePerLiter: Double, fullTank: Boolean, odoOverrideKm: Double): String {
        val prefs = getPrefs()
        var avgMileage = prefs.getFloat("avg_mileage", 45.0f).toDouble().coerceAtLeast(5.0)
        var odo = prefs.getFloat("virtual_odo_km", 0f).toDouble()
        var sinceFull = prefs.getFloat("dist_since_full_km", 0f).toDouble()

        if (odoOverrideKm > odo && odo > 0.0) {
            sinceFull = maxOf(sinceFull, odoOverrideKm - odo)
            odo = odoOverrideKm
        } else if (odoOverrideKm > 0.0 && odo == 0.0) {
            odo = odoOverrideKm
        }

        var tankMileage = 0.0
        val autoCalibrate = prefs.getBoolean("auto_calibrate", true)
        if (fullTank && liters > 0.1 && sinceFull > 1.0) {
            tankMileage = (sinceFull / liters).coerceIn(15.0, 80.0)
            if (autoCalibrate) {
                avgMileage = (avgMileage * 0.70) + (tankMileage * 0.30)
            }
            sinceFull = 0.0
        }

        val dateStr = SimpleDateFormat("d MMM, hh:mm a", Locale.US).format(Date())
        val entry = "{\"date\":\"$dateStr\",\"timestamp\":${System.currentTimeMillis()},\"amountTaka\":$amountTaka,\"liters\":$liters,\"fuelType\":\"$fuelType\",\"pricePerLiter\":$pricePerLiter,\"fullTank\":$fullTank,\"tankMileage\":$tankMileage}"

        val arr = try { org.json.JSONArray(prefs.getString("fuel_logs", "[]")) } catch (_: Exception) { org.json.JSONArray() }
        val updated = org.json.JSONArray()
        updated.put(org.json.JSONObject(entry))
        for (i in 0 until minOf(arr.length(), 49)) {
            updated.put(arr.get(i))
        }

        prefs.edit()
            .putFloat("avg_mileage", avgMileage.toFloat())
            .putFloat("fuel_price", pricePerLiter.toFloat())
            .putString("fuel_type", fuelType)
            .putFloat("virtual_odo_km", odo.toFloat())
            .putFloat("dist_since_full_km", sinceFull.toFloat())
            .putString("fuel_logs", updated.toString())
            .apply()

        return getTelemetryStateJson()
    }

    fun getPendingUnsyncedTripsJson(): String {
        return try {
            val tripPrefs = getSharedPreferences("n160_trips", Context.MODE_PRIVATE)
            val arr = org.json.JSONArray(tripPrefs.getString("trips", "[]"))
            val pending = org.json.JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (!obj.optBoolean("synced", true)) {
                    pending.put(obj)
                }
            }
            pending.toString()
        } catch (_: Exception) {
            "[]"
        }
    }

    fun markTripSynced(tripId: String) {
        if (tripId.isBlank()) return
        try {
            val tripPrefs = getSharedPreferences("n160_trips", Context.MODE_PRIVATE)
            val arr = org.json.JSONArray(tripPrefs.getString("trips", "[]"))
            var changed = false
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                if (id == tripId || (!obj.has("id") && "trip_${obj.optLong("timestamp", 0L)}" == tripId)) {
                    obj.put("id", tripId)
                    obj.put("synced", true)
                    changed = true
                }
            }
            if (changed) {
                tripPrefs.edit().putString("trips", arr.toString()).apply()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error marking trip synced: ${e.message}")
        }
    }

    fun importBackupJson(backupStr: String) {
        try {
            val root = org.json.JSONObject(backupStr)
            val trips = root.optJSONArray("trips")
            if (trips != null) {
                getSharedPreferences("n160_trips", Context.MODE_PRIVATE)
                    .edit().putString("trips", trips.toString()).apply()
            }
            val tel = root.optJSONObject("telemetry")
            if (tel != null) {
                val edit = getPrefs().edit()
                if (tel.has("avgMileage")) edit.putFloat("avg_mileage", tel.optDouble("avgMileage", 45.0).toFloat())
                if (tel.has("fuelPrice")) edit.putFloat("fuel_price", tel.optDouble("fuelPrice", 165.0).toFloat())
                if (tel.has("fuelType")) edit.putString("fuel_type", tel.optString("fuelType", "Octane"))
                if (tel.has("virtualOdoKm")) edit.putFloat("virtual_odo_km", tel.optDouble("virtualOdoKm", 0.0).toFloat())
                if (tel.has("distSinceFullKm")) edit.putFloat("dist_since_full_km", tel.optDouble("distSinceFullKm", 0.0).toFloat())
                if (tel.has("chainLastOdo")) edit.putFloat("chain_last_odo", tel.optDouble("chainLastOdo", 0.0).toFloat())
                if (tel.has("oilLastOdo")) edit.putFloat("oil_last_odo", tel.optDouble("oilLastOdo", 0.0).toFloat())
                if (tel.has("filterLastOdo")) edit.putFloat("filter_last_odo", tel.optDouble("filterLastOdo", 0.0).toFloat())
                if (tel.has("fuelLogs")) edit.putString("fuel_logs", tel.optJSONArray("fuelLogs")?.toString() ?: "[]")
                edit.apply()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error importing backup JSON: ${e.message}")
        }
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
        bleManager.removeListener(this)
        pauseGraceRunnable?.let { mainHandler.removeCallbacks(it) }
        maintenanceAlertRunnable?.let { mainHandler.removeCallbacks(it) }
        stopLocationUpdatesOnly()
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
