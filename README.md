# Screen Recorder (Android 10 or newer)
Pro version: Screen mode records the screen with system audio and/or microphone into an MP4 (Movies/ScreenRecordings). Audio mode records system audio and/or microphone into an M4A (Music/ScreenRecordings).

## Get the APK, option A: GitHub (no software to install)
1. Create a new repository on github.com.
2. Upload the CONTENTS of this folder, including the hidden `.github` folder.
   If the web upload skips it, use "Add file > Create new file", name it
   `.github/workflows/build.yml` and paste in that file's text.
3. Open the Actions tab, wait for "Build APK" to finish.
4. Download "ScreenRecorder-apk", unzip it, and install app-debug.apk on your phone
   (allow "Install unknown apps" when asked).

## Option B: Android Studio
Open this folder, let it sync (use Gradle 8.9 or newer if asked), press Run
with your phone connected.

## Limits set by Android
- Phone calls and apps that block audio capture record as silence.
- Protected screens (many banking and streaming apps) record as black.
- Use headphones with the mic on, to avoid hearing system sound twice.
- Video size is fixed to the orientation you start in.

## Note
The APK built this way is a debug build, for testing and personal use. Publishing
on Play Store needs a signed release build. A GitHub-built update may need the old
app uninstalled first, because each build machine uses a new debug key.
