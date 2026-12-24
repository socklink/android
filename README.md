# SockLink Android App

A modern, material-designed Android client for the **Android ↔ Desktop SockLink** ecosystem. This application is built with **Kotlin**, **Android SDK**, **Material You (Dynamic Colors)**, and **Coroutines**, enabling seamless synchronization and integration with the SockLink Desktop companion application over the local network.

---

## Key Features

- **Local Network P2P Discovery**: Automatically discovers and securely pairs with desktop clients on the local network via UDP broadcasting (port `8200`) and TCP sockets (port `8080`).
- **Universal Clipboard Sync**: Dynamically synchronizes clipboard content between the desktop and Android device in the background.
- **File & Media Sharing**: Send files, media, and images directly to and from your desktop. Uses Android's `FileProvider` to intercept native Android share intents (`SEND` / `SEND_MULTIPLE`).
- **Remote Desktop Media Control**: Monitor desktop playback and control volume levels from the palm of your hand.
- **Terminal**: Run shell commands on your desktop over the encrypted connection.
- **Live mode**: Say what you want the computer to do. The phone listens, works through the task step by step and answers aloud. It runs on Gemini Nano on the phone, which needs a phone with AICore, or on the Antigravity CLI on the computer: choose in **Settings**, where you can also sign in to Antigravity. Commands and risky clicks wait for your OK, by tap or by saying "yes". The AI is a piece of gel whose colour, shape and movement show whether it listens, thinks, works, asks or answers. Steady noise such as a fan is turned down before speech is recognized (Android 13 and later).
- **Quick Settings Tile**: Adds a system quick settings tile to trigger immediate clipboard synchronization.

---

## Project Structure

The codebase is structured under the `sols.sync` package namespace:

```text
app/
├── app/src/main/
│   ├── java/sols/sync/
│   │   ├── network/          # TCP/UDP connection and pairing protocols
│   │   │   ├── model/        # Broadcast models and protocol envelopes
│   │   │   ├── protocol/     # ServerMessage schemas and state handling
│   │   │   └── TcpClient.kt  # Low-level TCP connections and event loop
│   │   ├── agent/            # Live mode: control of the computer by voice
│   │   │   ├── core/         # Agents, loop and rules; no Android code, covered by unit tests
│   │   │   ├── brain/        # The model behind the Brain interface (Gemini Nano)
│   │   │   ├── desktop/      # Connection to the computer, reading its screen
│   │   │   ├── speech/       # Speech recognition and text-to-speech
│   │   │   ├── session/      # What the Live screen shows, as a pure state reducer
│   │   │   └── live/         # The Live screen, its sheets and the first-run setup
│   │   ├── system/           # OS-level integration and background services
│   │   │   ├── SyncService.kt# Foreground service keeping the P2P connection alive
│   │   │   └── ClipboardTileService.kt # Quick settings tile controller
│   │   ├── ui/               # Activities, view adapters, and UI layers
│   │   │   ├── MainActivity.kt        # Main device discovery list dashboard
│   │   │   ├── DeviceDetailActivity.kt # Device status and feature portal
│   │   │   └── TerminalActivity.kt    # Secure shell interface
│   │   └── SyncApp.kt        # Application subclass holding the global device/state cache
│   └── res/                  # Layout layouts, strings, menus, and XML definitions
├── gradle/                   # Dependency Catalog (libs.versions.toml)
├── build.gradle.kts          # Root gradle config
└── settings.gradle.kts       # Subproject and repository config
```

---

## Firebase Configuration & Integration

This project uses **Firebase Analytics** for usage insights. Live mode doesn't use Firebase: its model runs on the phone.

### Setting Up Firebase for the App

To build and run the app with Firebase capabilities enabled:

1. **Create a Firebase Project**:
   - Go to the [Firebase Console](https://console.firebase.google.com/).
   - Click **Add Project** and follow the steps to create a new project.

2. **Register the Android App**:
   - In your Firebase Project overview, click the Android icon to add an app.
   - Enter `sols.sync` as the **Android package name**. (Must match the `applicationId` in `app/build.gradle.kts`).
   - Click **Register App**.

3. **Download and Add `google-services.json`**:
   - Download the generated `google-services.json` file.
   - Place this file inside the `app/app/` subdirectory (i.e. `/home/adhil/projects/sync/app/app/google-services.json`).
   - Note: The `com.google.gms.google-services` gradle plugin is already applied to build and compile the application.

---

## Build & Development

### Prerequisites

- **JDK 11** or newer
- **Android SDK** (Target API Level 36, Minimum API Level 24)
- **Android Studio (Ladybug or newer recommended)**

### Build from Command Line

To assemble the debug application package (APK):

```bash
cd app
./gradlew assembleDebug
```

The compiled APK will be located under `app/app/build/outputs/apk/debug/app-debug.apk`.
