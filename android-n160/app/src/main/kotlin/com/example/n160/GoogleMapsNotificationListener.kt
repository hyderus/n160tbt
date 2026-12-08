package com.example.n160

import android.app.Notification
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log
import java.util.regex.Pattern

class GoogleMapsNotificationListener : NotificationListenerService() {

    companion object {
        private const val TAG = "GMapsNotification"
        const val GOOGLE_MAPS_PACKAGE = "com.google.android.apps.maps"

        @Volatile
        var isNavigating = false
            private set

        @Volatile
        var lastCueText = "No active Google Maps navigation"
            private set

        @Volatile
        var lastManeuverChar = 'G'
            private set

        @Volatile
        var lastDistanceMeters = 0
            private set

        @Volatile
        var lastStreet = ""
            private set

        @Volatile
        var lastRoundaboutExit = 0
            private set

        @Volatile
        var lastTotalDistanceMeters = 0
            private set

        @Volatile
        var lastEtaMinutes = 15
            private set

        interface GmapsListener {
            fun onGmapsNavUpdate(maneuver: Char, distanceMeters: Int, street: String, roundaboutExit: Int, fullText: String, totalDistanceMeters: Int = 0, etaMinutes: Int = 15)
            fun onGmapsNavEnded()
        }

        private var activeListener: GmapsListener? = null

        @Volatile
        private var activeService: GoogleMapsNotificationListener? = null

        fun setListener(listener: GmapsListener?) {
            activeListener = listener
        }

        fun retransmitActiveNavIfConnected(context: Context) {
            if (!isNavigating) return
            val ble = BajajBleManager.getInstance(context.applicationContext)
            if (ble.isConnected) {
                Log.i(TAG, "Re-transmitting active Google Maps cue on BLE connect: $lastManeuverChar ${lastDistanceMeters}m onto $lastStreet")
                ble.sendTurnByTurn(
                    lastManeuverChar,
                    lastDistanceMeters,
                    lastStreet,
                    lastRoundaboutExit,
                    lastTotalDistanceMeters,
                    lastEtaMinutes
                )
            }
        }

        fun retransmitOrScanActiveNav(context: Context) {
            if (isNavigating) {
                retransmitActiveNavIfConnected(context)
            } else {
                activeService?.scanActiveNotifications()
            }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingNavClearRunnable: Runnable? = null

    override fun onListenerConnected() {
        super.onListenerConnected()
        activeService = this
        Log.i(TAG, "GoogleMapsNotificationListener connected successfully! Scanning active notifications...")
        scanActiveNotifications()
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        if (activeService === this) activeService = null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activeService === this) activeService = null
    }

    private fun scanActiveNotifications() {
        try {
            val active = activeNotifications ?: return
            for (sbn in active) {
                if (sbn.packageName == GOOGLE_MAPS_PACKAGE) {
                    val notification = sbn.notification ?: continue
                    if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) continue
                    val extras = notification.extras ?: continue
                    val combined = extractAllNotificationText(extras, notification)
                    if (combined.isNotEmpty() && isNavigationNotification(combined, notification)) {
                        Log.i(TAG, "Found already-active Google Maps navigation on listener connect!")
                        onNotificationPosted(sbn)
                        break
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error scanning active notifications: ${e.message}")
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: return

        // Extract primary fields
        val title = (extras.getCharSequence(Notification.EXTRA_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE_BIG))?.toString() ?: ""
        val text = (extras.getCharSequence(Notification.EXTRA_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT))?.toString() ?: ""
        val subText = (extras.getCharSequence(Notification.EXTRA_SUB_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT)
            ?: extras.getCharSequence(Notification.EXTRA_INFO_TEXT))?.toString() ?: ""
        val ticker = notification.tickerText?.toString() ?: ""

        // 1. Check for SMS or WhatsApp to light up cluster envelope icon!
        val isSms = pkg in listOf(
            "com.google.android.apps.messaging",
            "com.samsung.android.messaging",
            "com.android.mms",
            "com.android.messaging"
        )
        val isWhatsApp = pkg == "com.whatsapp"

        if (isSms || isWhatsApp) {
            val sender = title.takeIf { it.isNotEmpty() } ?: (if (isSms) "SMS" else "WhatsApp")
            val alertType = if (isSms) 1 else 2
            Log.i(TAG, "Incoming ${if (isSms) "SMS" else "WhatsApp"} from '$sender' -> Lighting cluster envelope icon")
            val ble = BajajBleManager.getInstance(applicationContext)
            if (ble.isConnected) {
                ble.sendNotificationAlert(alertType, sender)
            }
            return
        }

        // 2. Fallback Call Notification detection (Dialer / InCallUI)
        val isCallNotification = notification.category == Notification.CATEGORY_CALL || pkg in listOf(
            "com.google.android.dialer",
            "com.android.dialer",
            "com.samsung.android.incallui",
            "com.android.incallui",
            "com.android.server.telecom"
        )
        if (isCallNotification && (title.isNotEmpty() || text.isNotEmpty())) {
            val ble = BajajBleManager.getInstance(applicationContext)
            if (ble.isConnected) {
                val numberMatch = Regex("[+\\d][\\d\\s\\-()]{5,}").find("$title $text")?.value?.trim() ?: ""
                val cleanTitle = title.trim()
                val callerName = if (cleanTitle.isNotEmpty() && cleanTitle != numberMatch && !cleanTitle.equals("Incoming call", true)) cleanTitle else ""
                val callerNumber = numberMatch.ifEmpty { if (callerName.isEmpty()) cleanTitle else "" }
                if (callerName.isNotEmpty() || callerNumber.isNotEmpty()) {
                    val lowerSub = "$text $subText".lowercase()
                    val callState = if (lowerSub.contains("ongoing") || lowerSub.contains("active")) 3 else 1
                    ble.onPhoneCallStateChanged(callState, callerName, callerNumber)
                }
            }
            return
        }

        if (pkg != GOOGLE_MAPS_PACKAGE) return
        if ((notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return

        val combined = extractAllNotificationText(extras, notification)
        if (combined.isEmpty()) return

        // Verify that this is an active navigation cue
        if (!isNavigationNotification(combined, notification)) {
            Log.d(TAG, "Ignored non-navigation notification from Maps: $combined")
            return
        }

        // Cancel any pending clear / NAV OFF debounce since new navigation data has arrived
        pendingNavClearRunnable?.let {
            mainHandler.removeCallbacks(it)
            pendingNavClearRunnable = null
        }

        parseAndDispatch(title, text, subText, ticker, combined)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        if (sbn.packageName == GOOGLE_MAPS_PACKAGE) {
            // Cancel any prior clear runnable
            pendingNavClearRunnable?.let { mainHandler.removeCallbacks(it) }

            // Check if there is still an active navigation notification from Google Maps
            try {
                val active = activeNotifications
                val hasActiveGmapsNav = active?.any { activeSbn ->
                    activeSbn.packageName == GOOGLE_MAPS_PACKAGE &&
                    activeSbn.notification != null &&
                    (activeSbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0 &&
                    activeSbn.notification.extras != null &&
                    isNavigationNotification(
                        extractAllNotificationText(activeSbn.notification.extras, activeSbn.notification),
                        activeSbn.notification
                    )
                } ?: false

                if (hasActiveGmapsNav) {
                    Log.i(TAG, "Google Maps notification removed, but active navigation notification still exists. Keeping cluster TBT active.")
                    return
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error checking active notifications: ${e.message}")
            }

            // Debounce for 5 seconds: Google Maps frequently removes and re-posts notifications during route recalculation or transitions
            pendingNavClearRunnable = Runnable {
                try {
                    val active = activeNotifications
                    val stillNavigating = active?.any { activeSbn ->
                        activeSbn.packageName == GOOGLE_MAPS_PACKAGE &&
                        activeSbn.notification != null &&
                        (activeSbn.notification.flags and Notification.FLAG_GROUP_SUMMARY) == 0 &&
                        activeSbn.notification.extras != null &&
                        isNavigationNotification(
                            extractAllNotificationText(activeSbn.notification.extras, activeSbn.notification),
                            activeSbn.notification
                        )
                    } ?: false

                    if (stillNavigating) {
                        Log.i(TAG, "Debounce expired, but Google Maps navigation is still active.")
                        return@Runnable
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Debounce check error: ${e.message}")
                }

                Log.i(TAG, "Google Maps navigation ended -> Sending NAV OFF to cluster")
                isNavigating = false
                lastCueText = "Navigation ended"
                BajajBleManager.getInstance(applicationContext).clearTurnByTurn()

                mainHandler.post {
                    activeListener?.onGmapsNavEnded()
                }
            }
            mainHandler.postDelayed(pendingNavClearRunnable!!, 5000L)
        }
    }

    private fun extractAllNotificationText(extras: Bundle, notification: Notification): String {
        val sb = StringBuilder()
        val keys = arrayOf(
            Notification.EXTRA_TITLE,
            Notification.EXTRA_TITLE_BIG,
            Notification.EXTRA_TEXT,
            Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_SUMMARY_TEXT,
            Notification.EXTRA_INFO_TEXT
        )
        for (key in keys) {
            val cs = extras.getCharSequence(key)
            if (!cs.isNullOrBlank()) {
                sb.append(cs).append(" | ")
            }
        }
        val textLines = extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)
        if (textLines != null) {
            for (line in textLines) {
                if (!line.isNullOrBlank()) {
                    sb.append(line).append(" | ")
                }
            }
        }
        if (!notification.tickerText.isNullOrBlank()) {
            sb.append(notification.tickerText).append(" | ")
        }
        notification.actions?.forEach { action ->
            if (!action.title.isNullOrBlank()) {
                sb.append(action.title).append(" | ")
            }
        }
        return sb.toString().trim()
    }

    private fun isNavigationNotification(combined: String, n: Notification): Boolean {
        // 1. Android official navigation category check
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            if (n.category == Notification.CATEGORY_NAVIGATION) return true
        }

        val lower = combined.lowercase()

        // 2. Navigation action check
        val hasNavAction = lower.contains("exit navigation") || lower.contains("exit") ||
                           lower.contains("route preview") || lower.contains("প্রস্থান") ||
                           lower.contains("re-center") || lower.contains("recenter")

        // 3. Directional and distance cues (English + Bengali)
        val hasNavKeywords = lower.contains("turn") || lower.contains("exit") ||
                lower.contains("roundabout") || lower.contains("rotary") ||
                lower.contains("u-turn") || lower.contains("uturn") ||
                lower.contains("onto") || lower.contains("toward") ||
                lower.contains("continue") || lower.contains("keep") ||
                lower.contains("straight") || lower.contains("head ") ||
                lower.contains("merge") || lower.contains("ramp") ||
                lower.contains("fork") || lower.contains("destination") ||
                lower.contains("arrived") || lower.contains("min") ||
                lower.contains("km") || lower.contains("m") ||
                // Bengali keywords
                lower.contains("বামে") || lower.contains("ডানে") ||
                lower.contains("সোজা") || lower.contains("চলুন") ||
                lower.contains("মোড়") || lower.contains("ঘুরুন") ||
                lower.contains("গন্তব্য") || lower.contains("পৌঁছে") ||
                lower.contains("কিমি") || lower.contains("মিটার") ||
                lower.contains("মিনিট") || lower.contains("বরাবর")

        val isOngoing = (n.flags and Notification.FLAG_ONGOING_EVENT) != 0 ||
                        (n.flags and Notification.FLAG_FOREGROUND_SERVICE) != 0

        return (hasNavKeywords && (isOngoing || hasNavAction)) ||
               (hasNavAction && hasNavKeywords) ||
               (n.category == "navigation")
    }

    private fun normalizeNumerals(input: String): String {
        val bengali = charArrayOf('০', '১', '২', '৩', '৪', '৫', '৬', '৭', '৮', '৯')
        var s = input
        for (i in 0..9) {
            s = s.replace(bengali[i], ('0'.code + i).toChar())
        }
        return s
    }

    private fun parseAndDispatch(title: String, text: String, subText: String, ticker: String, combinedRaw: String) {
        val combined = normalizeNumerals(combinedRaw)
        val normTitle = normalizeNumerals(title)
        val normText = normalizeNumerals(text)
        val normSubText = normalizeNumerals(subText)

        // 1. Parse Distance to next maneuver in meters (from title or text first)
        var distMeters = 100
        val distSource = if (normTitle.isNotEmpty() || normText.isNotEmpty()) "$normTitle | $normText" else combined
        val distMatcher = Pattern.compile(
            "(\\d+(?:[.,]\\d+)?)\\s*(km|k\\.m\\.|m|meter|metre|ft|feet|mi|mile|কিমি|মিটার|মি\\.)\\b",
            Pattern.CASE_INSENSITIVE
        ).matcher(distSource)

        if (distMatcher.find()) {
            val numStr = distMatcher.group(1)?.replace(',', '.') ?: "100"
            val num = numStr.toDoubleOrNull() ?: 100.0
            val unit = distMatcher.group(2)?.lowercase() ?: "m"
            distMeters = when {
                unit.startsWith("k") || unit.contains("কিমি") -> (num * 1000).toInt()
                unit in listOf("m", "meter", "metre") || unit.contains("মিটার") || unit.contains("মি") -> num.toInt()
                unit.startsWith("ft") || unit.startsWith("feet") -> (num * 0.3048).toInt()
                unit.startsWith("mi") -> (num * 1609.34).toInt()
                else -> num.toInt()
            }
        } else if (lastDistanceMeters > 0) {
            distMeters = lastDistanceMeters
        }

        // 2. Parse Total Distance (ETD) & ETA minutes from subText (e.g. "14 km • 25 min • 10:45 AM")
        var totalDistMeters = distMeters
        var etaMinutes = 15

        if (normSubText.isNotEmpty() || combined.isNotEmpty()) {
            val searchTarget = if (normSubText.isNotEmpty()) normSubText else combined
            val totalMatcher = Pattern.compile(
                "(\\d+(?:[.,]\\d+)?)\\s*(km|k\\.m\\.|mi|mile|কিমি)\\b",
                Pattern.CASE_INSENSITIVE
            ).matcher(searchTarget)
            if (totalMatcher.find()) {
                val numStr = totalMatcher.group(1)?.replace(',', '.') ?: ""
                val num = numStr.toDoubleOrNull()
                if (num != null) {
                    val unit = totalMatcher.group(2)?.lowercase() ?: "km"
                    totalDistMeters = when {
                        unit.startsWith("k") || unit.contains("কিমি") -> (num * 1000).toInt()
                        unit.startsWith("mi") -> (num * 1609.34).toInt()
                        else -> num.toInt()
                    }
                }
            }

            val etaMatcher = Pattern.compile("(?:(\\d+)\\s*(?:hr|hour|h|ঘণ্টা)\\s*)?(\\d+)\\s*(?:min|m|মিনিট)\\b", Pattern.CASE_INSENSITIVE).matcher(searchTarget)
            if (etaMatcher.find()) {
                val hrs = etaMatcher.group(1)?.toIntOrNull() ?: 0
                val mins = etaMatcher.group(2)?.toIntOrNull() ?: 15
                etaMinutes = hrs * 60 + mins
            }
        }

        // 3. Parse Roundabout Exit (1..8)
        var roundaboutExit = 0
        var exitMatcher = Pattern.compile("(\\d+)(?:st|nd|rd|th)?\\s+exit", Pattern.CASE_INSENSITIVE).matcher(combined)
        if (!exitMatcher.find()) {
            exitMatcher = Pattern.compile("exit\\s+(\\d+)", Pattern.CASE_INSENSITIVE).matcher(combined)
        }
        if (exitMatcher.find()) {
            roundaboutExit = exitMatcher.group(1)?.toIntOrNull() ?: 0
        }

        // 4. Parse Maneuver Character
        val cLower = combined.lowercase()
        val maneuverChar: Char = when {
            cLower.contains("u-turn") || cLower.contains("uturn") || cLower.contains("u turn") || cLower.contains("ইউ-টার্ন") || cLower.contains("ইউটার্ন") -> {
                if (cLower.contains("left") || cLower.contains("বাম")) 'O' else 'P' // O: U-Turn Left, P: U-Turn Right
            }
            cLower.contains("roundabout") || cLower.contains("rotary") || cLower.contains("traffic circle") || cLower.contains("গোলচত্বর") -> {
                if (roundaboutExit == 0) roundaboutExit = 1
                if (cLower.contains("left") || cLower.contains("বাম")) 'N' else 'U' // N: Roundabout Left, U: Roundabout Right
            }
            cLower.contains("sharp left") || cLower.contains("hard left") || cLower.contains("তীব্র বাম") || cLower.contains("শার্প বাম") -> 'E'
            cLower.contains("sharp right") || cLower.contains("hard right") || cLower.contains("তীব্র ডান") || cLower.contains("শার্প ডান") -> 'F'
            cLower.contains("slight left") || cLower.contains("bear left") || cLower.contains("veer left") || cLower.contains("হালকা বাম") -> 'C'
            cLower.contains("slight right") || cLower.contains("bear right") || cLower.contains("veer right") || cLower.contains("হালকা ডান") -> 'D'
            cLower.contains("turn left") || cLower.contains("take the left") || cLower.contains("বামে মোড়") || cLower.contains("বাম দিকে") -> 'I'
            cLower.contains("turn right") || cLower.contains("take the right") || cLower.contains("ডানে মোড়") || cLower.contains("ডান দিকে") -> 'J'
            cLower.contains("keep left") || cLower.contains("stay left") || cLower.contains("বামে থাকুন") -> 'Z'
            cLower.contains("keep right") || cLower.contains("stay right") || cLower.contains("ডানে থাকুন") -> 'X'
            cLower.contains("fork left") -> 'Q'
            cLower.contains("fork right") -> 'R'
            cLower.contains("ramp left") -> 'K'
            cLower.contains("ramp right") || cLower.contains("take the ramp") -> 'L'
            cLower.contains("merge") || cLower.contains("যুক্ত") -> 'V'
            cLower.contains("arrived") || cLower.contains("destination") || cLower.contains("reached") || cLower.contains("গন্তব্য") || cLower.contains("পৌঁছে") -> 'H'
            cLower.contains("straight") || cLower.contains("continue") || cLower.contains("head") || cLower.contains("সোজা") || cLower.contains("চলুন") -> 'G'
            else -> {
                if (cLower.contains("left") || cLower.contains("বাম")) 'I' else if (cLower.contains("right") || cLower.contains("ডান")) 'J' else 'G'
            }
        }

        // 5. Parse Road / Street Name
        var street = ""
        val streetMatcher1 = Pattern.compile("(?:onto|towards?|বরাবর)\\s+([^•|\\n]+)", Pattern.CASE_INSENSITIVE).matcher(combined)
        if (streetMatcher1.find()) {
            val cand = cleanStreetCandidate(streetMatcher1.group(1) ?: "")
            if (!isManeuverPhrase(cand)) street = cand
        }

        if (street.isEmpty()) {
            val streetMatcher2 = Pattern.compile("\\bon\\s+([^•|\\n]+)", Pattern.CASE_INSENSITIVE).matcher(combined)
            if (streetMatcher2.find()) {
                val cand = cleanStreetCandidate(streetMatcher2.group(1) ?: "")
                if (!isManeuverPhrase(cand)) street = cand
            }
        }

        if (street.isEmpty()) {
            for (part in listOf(normText, normTitle, normSubText)) {
                for (sub in part.split("•")) {
                    val cand = cleanStreetCandidate(sub)
                    if (cand.length >= 2 && !isManeuverPhrase(cand)) {
                        street = cand
                        break
                    }
                }
                if (street.isNotEmpty()) break
            }
        }

        if (street.isEmpty()) {
            street = if (maneuverChar == 'H') "Destination" else "Route"
        }

        // Clean to 30 ASCII chars
        street = street.take(30).trim()

        isNavigating = true
        lastManeuverChar = maneuverChar
        lastDistanceMeters = distMeters
        lastTotalDistanceMeters = totalDistMeters
        lastEtaMinutes = etaMinutes
        lastStreet = street
        lastRoundaboutExit = roundaboutExit
        lastCueText = "${distMeters}m $maneuverChar onto $street (ETD: ${totalDistMeters / 1000}km)"

        Log.i(TAG, "Google Maps Sync => Maneuver: '$maneuverChar', Dist: ${distMeters}m, ETD: ${totalDistMeters}m, ETA: ${etaMinutes}m, Street: '$street', Exit: $roundaboutExit")

        // Transmit live cue to physical motorcycle cluster via singleton BajajBleManager
        val ble = BajajBleManager.getInstance(applicationContext)
        if (ble.isConnected) {
            ble.sendTurnByTurn(maneuverChar, distMeters, street, roundaboutExit, totalDistMeters, etaMinutes)
        } else {
            Log.w(TAG, "BajajBleManager is not connected; TBT cue parsed but not transmitted over BLE.")
        }

        mainHandler.post {
            activeListener?.onGmapsNavUpdate(maneuverChar, distMeters, street, roundaboutExit, combined, totalDistMeters, etaMinutes)
        }
    }

    private fun cleanStreetCandidate(raw: String): String {
        return raw.replace(Regex("\\d+(?:[.,]\\d+)?\\s*(km|k\\.m\\.|m|meter|metre|ft|feet|mi|mile|কিমি|মিটার|মি\\.)\\b", RegexOption.IGNORE_CASE), "")
            .replace(Regex("^[•|\\-–—\\s]+"), "")
            .replace(Regex("[•|\\-–—\\s]+$"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun isManeuverPhrase(s: String): Boolean {
        val sl = s.lowercase()
        return listOf(
            "turn", "fork", "ramp", "exit", "roundabout", "merge", "u-turn", "uturn",
            "the right", "the left", "destination", "arrived", "continue", "straight",
            "min", "remaining", "eta", "মোড়", "ঘুরুন", "চলুন", "সোজা", "গন্তব্য", "পৌঁছে"
        ).any { sl.contains(it) }
    }
}
