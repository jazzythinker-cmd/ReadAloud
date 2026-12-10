# ReadAloud - Android TTS App

Reads aloud content from web pages, PDFs, or text shared to the app.

## Features
- **Share from anywhere**: Browser (Chrome, Firefox), PDF readers, any app with share menu
- **Web pages**: Extracts article text (removes ads, nav, scripts)
- **PDFs**: Extracts text using PDFBox
- **Background playback**: Foreground service keeps reading when app is minimized
- **Playback controls**: Play/Pause/Stop, speed & pitch adjustment

## Project Structure
```
ReadAloud/
├── app/
│   ├── build.gradle
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/readaloud/readaloud/
│       │   ├── MainActivity.kt       # Main UI + share intent handling
│       │   └── TTSForegroundService.kt # Background TTS playback
│       ├── res/
│       │   ├── layout/activity_main.xml
│       │   ├── values/strings.xml, colors.xml, themes.xml
│       │   └── xml/backup_rules.xml, data_extraction_rules.xml
├── build.gradle
├── settings.gradle
├── gradle.properties
└── gradle/wrapper/gradle-wrapper.properties
```

## Requirements
- **JDK 17+** (Android Gradle Plugin 8.3 requires JDK 17)
- **Android SDK** (API 34 / Android 14)
- **Android Studio** or command line tools

## Build & Run

### Option 1: Android Studio (Recommended)
1. Install Android Studio from developer.android.com
2. Open this folder as a project
3. Let Gradle sync
4. Run on device/emulator (API 24+)

### Option 2: Command Line
```bash
# Install JDK 17+ and Android SDK first
export JAVA_HOME=/path/to/jdk-17
export ANDROID_HOME=/path/to/android-sdk
export PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools

# Accept licenses
yes | sdkmanager --licenses

# Build
./gradlew assembleDebug

# Install to connected device
./gradlew installDebug
```

## Usage
1. Open any web page in Chrome → Share → **ReadAloud**
2. Open PDF in any reader → Share → **ReadAloud**
3. Select text anywhere → Share → **ReadAloud**
4. App opens, extracts text, tap **Play**

## Permissions
- `INTERNET` - Fetch web pages
- `READ_EXTERNAL_STORAGE` - Read shared PDF files
- `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK` - Background TTS

## Dependencies
- `org.apache.pdfbox:pdfbox-android:3.0.2` - PDF text extraction
- `org.jsoup:jsoup:1.17.2` - HTML parsing/cleaning
- `kotlinx-coroutines-android:1.7.3` - Background work

## Notes
- Uses Android's built-in TTS engine (no cloud API needed)
- Handles `ACTION_SEND`, `ACTION_SEND_MULTIPLE`, `ACTION_VIEW` intents
- `singleTask` launch mode prevents duplicate instances
- Foreground service shows persistent notification with controls