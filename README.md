# Media Compressor (Android)

Pick many images and videos at once and compress them on the phone.

- **Images → WebP**, lossy quality 90, transparency kept, EXIF copied, colour profile kept.
  Same rules as `convert_image_to_webp()`. Images over 16383 px are skipped and left as they are.
- **Videos → MP4** re-encoded with the phone's hardware encoder:
  H.265/HEVC when available (about 40–50% smaller than H.264), otherwise H.264. AAC audio.
  Settings: quality (High / Balanced / Smallest) and max resolution (keep / 1080p / 720p).
  If the compressed video isn't smaller, it is discarded and the original is marked "Already optimal".
- Originals are never deleted. Output goes to `Pictures/MediaCompressor` and `Movies/MediaCompressor`.
- Needs Android 10 or newer. No storage permissions requested.
- You can also select files in Gallery and use **Share → Media Compressor**.

## Camera (v2)

Open it with the **Camera** button or the separate **MC Camera** icon. Captures go to `DCIM/MediaCompressor`.

- **Photo:** the highest-quality capture mode with JPEG quality 100, at the highest resolution Android gives this app.
  Optional vendor **HDR / Night / Auto** modes if the phone offers them to other apps.
  Flash, tap to focus, pinch zoom and zoom presets (0.6x / 1x / 2x / 3x, depending on which lenses the phone exposes).
  After each shot the photo is converted to **WebP q90**.
- **Video:** 4K or 1080p, optional 60 fps, stabilisation and 10-bit HDR (HLG), recorded at a high bitrate.
  After recording it is re-encoded to **HEVC** at full resolution. If the HEVC copy isn't smaller, the original is kept instead.
- **Settings (⚙):** WebP on/off, HEVC on/off, keep originals too, 4K, 60 fps, stabilisation, HDR video.
- Processing runs in the background one item at a time, so you can keep shooting.

## Get the APK without installing anything (GitHub Actions)

1. Create a new **private** repo on GitHub and push this folder to it:
   ```
   git init && git add . && git commit -m "Media Compressor"
   git branch -M main
   git remote add origin https://github.com/<you>/MediaCompressor.git
   git push -u origin main
   ```
2. On GitHub open **Actions → Build APK**. The build takes about 5 minutes.
3. Open the finished run, download **MediaCompressor-apk** (a zip), and unzip it to get `MediaCompressor.apk`.

## Or build with Android Studio

Open this folder in Android Studio (Ladybug or newer). Then use
**Build → Build App Bundle(s) / APK(s) → Build APK(s)**.
From a terminal you can run `gradlew assembleRelease` instead.
The APK is written to `app/build/outputs/apk/release/app-release.apk`.

## Install on ColorOS (OPPO / OnePlus / realme)

1. Copy the APK to the phone and tap it in **Files**.
2. Allow **Install unknown apps** for Files when prompted.
3. ColorOS may run a "security scan" or warn that the app is unknown. Choose **Install anyway**.
   The app is signed with a debug key because it is not from the Play Store.
4. Keep the app open while it compresses. It keeps the screen on, but ColorOS may pause apps that are sent to the background.
   For long video batches you can also set **Settings → Battery → App battery management → Media Compressor → Allow background activity**.
