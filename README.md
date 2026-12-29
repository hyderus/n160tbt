# Cluster Companion — Pulsar N160 Bluetooth Cluster & Turn-by-Turn GPS Navigation

A dedicated, modern Android & iOS companion app for the **Bajaj Pulsar N160 USD (Dual Channel ABS)** motorcycle that interfaces with the digital instrument cluster via Bluetooth Low Energy (BLE) and delivers real-time Turn-by-Turn (TBT) navigation, native background GPS ride telemetry, and caller/message alerts in a frosted **Liquid Glass** UI.

![Cherry Blossom Badge](icon-192.png)

## 🚀 Key Features

- **Pulsar N160 Cluster Link (BLE):**
  - Connects to the motorcycle's digital instrument cluster via BLE GATT service.
  - Auto-reconnects to paired/bonded Pulsar clusters automatically on app launch and resume.
  - Sends incoming call (with 3-second alternating Caller Name & Number display), SMS, and WhatsApp alerts directly to the cluster LCD.
  - **Immediate Call Priority:** Real phone calls immediately take over the Caller ID popup regardless of active cluster banners or TBT details, then automatically restore normal display/data when the call ends.
  - **Personalized Welcome Banner:** Optional **Rider Profile → Name** setting in the CT menu displays `WELCOME BACK (NAME) PLEASE RIDE WITH CAUTION` via the Caller ID popup on Bluetooth connect.

- **Turn-by-Turn (TBT) Google Maps Sync:**
  - Automated integration with Google Maps Turn-by-Turn notifications (serialized BLE GATT queue for reliable cluster updates).
  - 1-Tap Google Maps Launch with **automatic search bar focus** (opens Google Maps directly into destination search with active keyboard and recent history).
  - Translates all 22 official maneuver icons (straight, turn right/left, sharp/slight turns, U-turn, roundabouts with exit numbers, highway ramp/fork) plus live ETD & ETA directly into cluster display packets.
  - **300m Turn Threshold & Caller ID Turn Details:** Keeps the cluster displaying **Straight** when an upcoming turn is more than 300m away, switches to the turn icon once within 300m, and shows live distance prompts (e.g. `LEFT IN 200 METER`, `LEFT IN 150 METER`) on the Caller ID popup until the turn completes.

- **Automatic GPS Ride Tracker:**
  - Native background `LocationManager` tracking inside the foreground service (`connectedDevice|location`) records distance, duration, top speed, and average speed even when Google Maps is on screen or the display is locked.
  - Dynamically shows `Tracking` while Google Maps TBT is active and warns if Location permission or GPS is disabled.

- **Liquid Glass UI & Offline Assets:**
  - Frosted translucent Liquid Glass cards, modals, buttons, and a 60fps draggable/scrubbable bottom navigation dock (`Cluster Link`, `Maps`, `Trips`, `CT`).
  - Pre-compiled offline `tailwind.css` and bundled `lucide.min.js` so styling and icons never break offline or on RAM resume.

- **Console Telematics & Alerts:**
  - Clean card-based hardware testing suite for incoming call alerts, SMS/WhatsApp notifications, and all official navigation maneuvers.

- **Android Compatibility:**
  - Compatible with Android 7.0 (Nougat / API 24) through **Android 17 (API 36)**.
  - Supports `connectedDevice|location` foreground services, in-app OTA updates, predictive back gestures, and 16 KB page-size memory architectures.

---

## 📦 Direct Downloads & Releases

- **Android (Direct Install):** [`n160.apk`](n160.apk) (Compiled with SDK 36, Version 1.3.23)
- **iPhone / iOS (Sideloadable):** [`n160.ipa`](https://github.com/hyderus/n160tbt/releases) (Built via GitHub Actions cloud runner)

### 📲 Installing on iPhone with Sideloadly (Free & Easy):
1. Download **[Sideloadly](https://sideloadly.io/)** (Free for Windows/macOS).
2. Connect your iPhone to your PC via USB cable.
3. Download `n160.ipa` from the [Releases](https://github.com/hyderus/n160tbt/releases) page and drag it into Sideloadly.
4. Enter your free Apple ID and click **Start**. The app installs directly onto your iPhone home screen!

---

## 🛠 Project Structure

```
├── n160.apk                       # Signed Android Release APK (v1.3.23)
├── version.json                   # OTA update manifest checked by AppUpdateManager
├── index.html                     # Responsive Liquid Glass dashboard web view
├── n160.html                      # Synced dashboard copy
├── tailwind.css                   # Pre-compiled offline Tailwind CSS
├── lucide.min.js                  # Bundled offline Lucide icon library
├── README.md
├── .github/workflows/
│   └── build-ios.yml              # Automated cloud compilation for iOS (.ipa)
├── android-n160/                  # Android Studio Kotlin project
│   ├── app/
│   │   ├── src/main/
│   │   │   ├── AndroidManifest.xml
│   │   │   ├── assets/            # index.html, tailwind.css, lucide.min.js, images
│   │   │   ├── kotlin/com/example/n160/
│   │   │   │   ├── MainActivity.kt
│   │   │   │   ├── BajajBleManager.kt
│   │   │   │   ├── BajajBleService.kt
│   │   │   │   ├── AppUpdateManager.kt
│   │   │   │   ├── GoogleMapsNotificationListener.kt
│   │   │   │   └── MapSearchAccessibilityService.kt
│   │   │   └── res/               # Mipmap densities, drawables & XML configs
│   │   └── build.gradle.kts
│   └── gradlew.bat
└── ios-n160/                      # Swift iOS native project (CoreBluetooth, WKWebView)
    ├── N160/
    │   ├── ViewController.swift   # BLE GATT 0x1000, CoreLocation & WebKit Bridge
    │   ├── Info.plist             # iOS permissions & background BLE modes
    │   └── www/                   # Embedded index.html, tailwind.css, lucide.min.js
    └── project.yml                # XcodeGen automated project configuration
```

---

## 🔧 Building from Source

```bash
cd android-n160
./gradlew assembleDebug
```
The output APK will be generated at `app/build/outputs/apk/debug/app-debug.apk`.

---

## 📄 License
MIT License. Developed for Bajaj Pulsar N160 USD riders.
