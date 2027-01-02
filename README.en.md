# Desktop Pet Generator

An Android desktop pet generator — upload any GIF sticker, and it becomes an interactive floating desktop pet.

> **This project was AI-assisted (Doubao)**. Code, icon generation scripts, and project structure were all completed by AI. Free to use, modify, and distribute.

## Download

**[Download the latest APK](https://github.com/fish133/pet-generator/releases/download/latest/pet-generator-latest.apk)** (Releases currently v2.7.0, debug-signed)

> Source is now at **v2.7.2** (versionCode 64). Release signing secrets are not configured yet, so CI cannot publish a release-signed build; the `latest` asset is still the **debug-signed** v2.7.0. It installs directly but is not compatible with the release signature — **uninstall the old version first**. Once CI signing secrets are set, v2.7.2 will be published as a properly signed build.

Also available on the [Releases page](https://github.com/fish133/pet-generator/releases/tag/latest).

## Screenshots

![Main screen](screenshot-main.jpg)

## Features

- **GIF to pet**: pick any GIF from your gallery, frames are extracted automatically
- **Frame count options**: choose 12 / 15 / 30 frames when uploading, balancing smoothness and detail
- **Trim before upload**: after picking a GIF, drag two sliders to choose the segment to keep (by percentage of duration); only frames inside that range are extracted
- **Pet pack import/export**: bundle GIFs with bubbles, size and sound settings into a zip; import merges GIFs and applies the pack's appearance settings
- **Tap to switch GIF**: tap the pet to play the next GIF
- **Random emoji**: every 10-40 seconds a random GIF emoji plays, then returns to idle
- **Tap sound effects**: optional duck or bing-bing sound, plays when you tap the pet
- **Long-press menu**: open emoji menu, switch idle GIF, long-press to delete, close the pet
- **Custom size**: slider from 80 to 800dp
- **Speech bubbles**: custom lines (one per line), popping up randomly every 10-40 seconds
- **Free drag**: hold and drag the pet anywhere on screen
- **Multi-GIF management**: switch on demand, memory-friendly (only loads the currently playing frames)

## Requirements

- Android 7.0 (API 24) and above, tested compatible with Android 16

## Usage

1. Install and open the app
2. Choose GIF frame count (12/15/30)
3. Tap "Upload GIF Sticker" and pick a GIF from your gallery
4. Drag the two sliders to choose the segment to keep, then tap "Extract segment"
5. Wait for parsing to finish ("N frames extracted")
6. Tap "Start Pet" and grant the floating window permission
7. The pet appears on your screen

**Controls:** tap to switch GIF - long-press for menu - drag to move

**Sound effects:** below the bubble text on the main screen, enable "Tap Sound Effect" and choose Duck or Bing-bing.

## Changelog

### v2.7.2
- Fixed pet-pack import validating only file bytes, not pixel dimensions: huge-dimension frames (which can still be small on disk) could OOM the process when decoded for playback. Import and export now check frame width/height from the header (max 1024px); `loadGifFrames` decodes with `inSampleSize` based on the longest side and catches `Throwable` (including OOM)
- Fixed export having no limits, so a pack exported by the app could fail to import: export now pre-checks the same limits as import (≤200 GIFs, ≤30 frames per GIF, ≤6400 entries, ≤300MB, ≤1024px frames, ≤8MB per frame, ≤256KB manifest) and fails with a clear message; the entry limit was raised from 6000 to 6400 to fit 200×30 frames + manifest + directory entries
- Fixed the `UPDATE_SIZE` broadcast after import missing the `size` extra (a no-op on the service side): it now carries the imported size
- Fixed old (v2.7.0) imported long GIFs still risking OOM and being rejected on export: playback and export now use only the first 30 frames; import reports a clear error for GIFs over 30 frames instead of silently dropping them
- Fixed the export button saying "no GIFs to export" right after launch before `gifCount` was filled in

### v2.7.1
- Fixed potential OOM when importing pet packs: capped frames per GIF at 30 (matching the 30-frame upload limit), so third-party or modified packs cannot blow up memory with a batch of 512x512 bitmaps (120 frames ≈ 120MB)
- Fixed the zip entry limit being bypassable via directory entries: directory entries are now counted toward the entry limit

### v2.7.0
- Added trim-before-upload: after picking a GIF, a dialog with start/end sliders chooses the segment to extract
- Added pet pack import/export: bundle GIFs plus bubble text, size and sound settings into a zip; import merges GIFs and applies appearance settings, with path/size/entry validation

### v2.6.3
- Fixed out-of-bounds / divide-by-zero risks when the sticker list is concurrently replaced during switch/delete (snapshot the list before indexing)

### v2.6.2
- Fixed a crash when starting the pet: `startForeground` was called too late (at the end of `onCreate`), so when `addView` failed early the `startForegroundService` 5-second contract was violated
- Added `onStartCommand` returning `START_STICKY` so the pet is restored after the process is reclaimed
- Fixed a flash of the old GIF after switching GIFs by tap or from the menu
- Fixed the GIF menu growing past the screen with many items (`ScrollView` has no `android:maxHeight` attribute)
- Fixed an out-of-bounds crash when deleting/refreshing stickers

### v2.6.1
- Fixed navigation keys being nearly invisible on the light navigation bar (dark nav icons on Android 8.0+, default dark bar on 7.x)

### v2.6.0
- UI refactor: hero card plus grouped cards for stickers, size, bubbles and sound; unified colors, rounded corners and hierarchy

### v2.5.8
- Fixed unsigned APK in releases
- Fixed dp being used as px for the pet size
- Wired up the main-screen preview; remembers dragged position

### v2.4.1
- Fixed OOM crash when uploading oversized GIFs by creating a Bitmap at its original size; work size is now capped
- Denser frame-estimation sampling (20ms step, 2px) reduces missed fast-animation frames that made the GIF appear frozen
- Raised the estimation cap to 16 seconds so the latter half of long GIFs is no longer lost
- Corrected the first random-emoji trigger from 8s to 10s to match the 10-40s rhythm

### v2.4.0
- New random emoji: every 10-40 seconds a random GIF emoji plays, then returns to idle
- Same rhythm as the speech bubbles, making the pet more lively

### v2.3.4
- Security: broadcast receiver set to NOT_EXPORTED to prevent other apps from spoofing controls
- Logic: GIF frame estimation now has an iteration cap to prevent long GIFs from freezing
- Performance: replaced frequent new Thread with a thread pool
- Resources: removed READ_EXTERNAL_STORAGE (ineffective on Android 13+)
- Display: rewrote placeholder drawing coordinates so it is visible when no assets are loaded

### v2.3.3
- Fixed SeekBar crash on startup caused by out-of-range size storage
- Clamped stored size to the valid 80-800dp range

### v2.3.2
- Officially signed release (release keystore), no longer a debug certificate
- Installation no longer shows a security warning

### v2.3.1
- Fixed loadFramesForGif immediately recycling old Bitmaps causing animation thread black screen/crash
- Changed to delay recycling old frames by 500ms, waiting for the animation to switch before freeing memory

### v2.3.0
- Added tap sound effects: duck + bing-bing (choose one)
- Sound effect toggle below the bubble text, plays when tapping the pet
- Pet size range expanded to 80-800dp, default 280dp

### v2.2.2
- Fixed Bitmap recycling crash caused by loadFramesForGif multi-thread race
- getCurrentIdleFrames no longer does file I/O on the main thread
- MainActivity GIF count moved to a background thread

### v2.2.0
- Frame count selection (12/15/30) when uploading GIFs
- 12 frames smoother and lighter; 30 frames more detailed

### v2.1.0
- Package renamed: com.doubao.pet.littlewhale to com.petgen.app
- Theme renamed to Theme.PetGen
- Fixed long-press menu crash (removed theme attribute dependency)

## Building

Environment: JDK 17 + Android SDK (platform 34) + Gradle 8.2

```bash
pip install Pillow && python3 generate_icon.py
gradle assembleRelease
```

Release signing credentials and keystore are not committed. Locally put `petgen.keystoreFile`, `petgen.storePassword`, `petgen.keyAlias`, and `petgen.keyPassword` in `local.properties`; CI injects them from GitHub Secrets.

## Technical highlights

- Floating window: WindowManager + TYPE_APPLICATION_OVERLAY
- Foreground service: specialUse type, compatible with Android 14+
- GIF parsing: android.graphics.Movie frame extraction with uniform sampling
- Sound playback: SoundPool low latency, supports rapid tapping
- Memory optimization: on-demand frame loading, timely Bitmap recycling
- Broadcast communication: main screen to Service local broadcast (NOT_EXPORTED)

## Project structure

```
app/src/main/java/com/petgen/app/
├── MainActivity.kt          # Main screen
├── PetFloatingService.kt    # Floating window service
├── GifUtils.kt              # GIF parsing utilities
└── PetPackUtils.kt          # Pet pack import/export
app/src/main/res/raw/
├── duck.mp3                 # Duck sound effect
└── bingbing.mp3             # Bing-bing sound effect
generate_icon.py             # Icon generation script
screenshot-main.jpg          # Interface screenshot
.github/workflows/build.yml  # Auto-release APK
```

## License

MIT License
