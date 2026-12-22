# FastGrab

A small, fast downloader for Android 8 and newer. Each build must pass its tests on Android 10 before it is published. It handles video sites, plain files, magnet links and torrents.

## Get the app

Every push to `main` builds the app on GitHub, tests it on an Android 10 emulator and publishes the APK under **Releases**. Open that page on your phone and install `FastGrab-arm64-v8a.apk`. If Android says it is not compatible, use `FastGrab-armeabi-v7a.apk`.

## How it works

| Part | Technology |
| --- | --- |
| App and screens | Kotlin, Jetpack Compose |
| Files and videos | Own engine: up to 32 connections that stay busy to the end, resume, 64 KB of memory per connection |
| Looking up links | yt-dlp, kept loaded between links and updated from inside the app |
| Joining and music | FFmpeg |
| Player | Media3 ExoPlayer |
| Torrents | aria2 |
| Background work | Foreground service. It holds the phone awake only while data is moving |
| List | SQLite |

Files are saved in `Download/FastGrab`. Unfinished parts live in `Download/FastGrab/.unfinished`.

| Folder | Contents |
| --- | --- |
| `app/src/main/java/app/fastgrab/engine` | Download logic without Android code |
| `app/src/main/java/app/fastgrab/core` | Queue, service, storage, settings |
| `app/src/main/java/app/fastgrab/ui` | Screens |
| `app/src/test` | Engine tests against a server that misbehaves on purpose |
| `app/src/androidTest` | Full downloads on a real Android system |

## Build it yourself

Needs JDK 17 and the Android SDK:

    ./gradlew testDebugUnitTest assembleRelease

## Signing

Android only installs an update that is signed with the same key as the installed app. By default the build creates a key and keeps it in the GitHub Actions cache. GitHub clears caches that are unused for about a week, and after that you have to uninstall the old version before installing a new one.

To keep one key for good, add two repository secrets: `FASTGRAB_KEYSTORE_BASE64` (a PKCS12 keystore with the alias `fastgrab`, encoded as base64) and `FASTGRAB_KEYSTORE_PASSWORD`. Do this before sharing the app or making the repository public.

## Limits

- Videos with copy protection (Netflix and similar) and videos that need an account cannot be downloaded.
- One video per link. Playlists are not supported yet.

Only download what you own or have permission to save. Many sites, YouTube included, forbid downloading in their terms.

## Licence

GPL-3.0, because the app includes youtubedl-android, which uses that licence.
