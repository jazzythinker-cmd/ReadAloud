# ReadAloud - Android TTS App

Reads aloud content from web pages, PDFs, or text shared to the app.

## Features
- **Share from anywhere**: Browser (Chrome, Firefox), news apps, PDF readers, any app with a share menu.
  Links are found anywhere in shared text (e.g. "Headline https://...").
- **Web articles**: Picks the article body (article/main/JSON-LD), skips menus, footers, ads and "Also read" lines.
  Pages that block simple fetches or render with JavaScript are opened in a hidden WebView instead.
- **Long articles**: Text is read sentence by sentence (Android TTS refuses inputs over ~4000 chars).
  Pause/Resume continues where it stopped; skip back/forward buttons.
- **Floating bubble**: Copy any text or link in any app, tap the bubble to hear it. Tap again to pause,
  long-press to stop, drag to move.
- **Text selection**: Select text in any app and choose **Read Aloud** from the menu.
- **English, Hindi and Bengali**: Each sentence's script is detected and read with a matching voice
  (Indian English, हिन्दी, বাংলা), so mixed-language text switches voices mid-article. Pick a voice per
  language in Settings; Google's "natural, online" voices sound the most human.
- **In-app input**: Paste a link or any text into the box, use **Paste & read**, or **Open PDF**.
- **Reading view**: The sentence being read is highlighted; tap any sentence to jump there.
- **Natural speech**: Pauses between sentences, paragraphs and pages, like a person reading.
  Optional **Studio voices** (Settings): Google Cloud Chirp 3 HD voices for Bengali, Hindi and Indian
  English, using your own Google Cloud API key (Text-to-Speech API enabled; ~1M characters/month free,
  then billed by Google). Audio is fetched a few sentences ahead; any error falls back to phone voices.
- **Photos**: **Photo** button takes a picture or picks up to 20 from the gallery; images shared to
  the app or opened with **File** also work. Text is recognised on the phone (Bengali, Hindi, English);
  several photos are read in order as pages.
- **archive.org**: Book links (`archive.org/details/...`) are read page by page from archive.org's own
  OCR text, or from the book's PDF when that text is missing or unusable; a link to a page starts there.
  Wayback Machine links are read without the Wayback toolbar. Borrow-only books can't be downloaded.
- **PDFs**: Reads page by page with **Go to page** navigation. Embedded text comes from pdfbox-android
  (Bengali/Hindi letter order repaired). Scanned pages, and Bengali PDFs whose fonts hide the real text
  (including Bijoy/SutonnyMJ), are read with Tesseract OCR (Bengali, Hindi, English). Reading starts
  after the first page; later pages are prepared in the background.
- **Background playback**: Notification with Pause/Resume/Stop keeps reading when the app is minimised

## Project Structure
```
ReadAloud/
├── app/
│   ├── build.gradle
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml
│       ├── java/com/readaloud/readaloud/
│       │   ├── MainActivity.kt          # Main UI + share intent handling
│       │   ├── Reader.kt                # Shared TTS engine: voices, chunked playback, loading
│       │   ├── ArticleLoader.kt         # URL detection, article extraction, sentence chunking
│       │   ├── ReaderService.kt         # Background playback notification + floating bubble
│       │   └── ClipboardReadActivity.kt # Bubble tap / text-selection entry point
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
3. Select text anywhere → **Read Aloud** (selection menu) or Share → **ReadAloud**
4. Reading starts automatically. Or tap **Show floating bubble**, copy anything, tap the bubble.

For the most natural Indian voice: install/update *Speech Services by Google*, then in the app tap
**Get Indian voices** → English (India) and download a voice. Pick it in the **Voice** list.

## Permissions
- `INTERNET` - Fetch web pages
- `READ_EXTERNAL_STORAGE` - Read shared PDF files
- `FOREGROUND_SERVICE` + `FOREGROUND_SERVICE_MEDIA_PLAYBACK` - Background TTS
- `SYSTEM_ALERT_WINDOW` - Floating bubble ("Display over other apps")
- `POST_NOTIFICATIONS` - Playback controls notification

## Dependencies
- `com.tom-roush:pdfbox-android:2.0.27.0` - PDF text extraction
- `Tesseract4Android 4.8.0` (JitPack) + `tessdata_fast` ben/hin/eng models in `assets/tessdata` - OCR
- `org.jsoup:jsoup:1.17.2` - HTML parsing/cleaning
- `kotlinx-coroutines-android:1.7.3` - Background work

## Notes
- Uses the on-device TTS engine (Google's engine preferred); no API key needed
- Handles `ACTION_SEND`, `ACTION_SEND_MULTIPLE`, `ACTION_VIEW` intents
- `singleTask` launch mode prevents duplicate instances
- Foreground service shows persistent notification with controls