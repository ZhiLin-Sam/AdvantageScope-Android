# AdvantageScope Lite for Android

An Android WebView wrapper for [AdvantageScope Lite](https://github.com/Mechanical-Advantage/AdvantageScope),
the browser build of AdvantageScope. The Android app embeds and starts a local HTTP server (a Java port
of AdvantageScope's `lite/lite_server.py`) and loads the Lite web app from `127.0.0.1`.

## What is included

- Compiled AdvantageScope Lite web app (bundles, bundled field/robot/joystick assets, embedded docs)
- In-app HTTP server on `127.0.0.1:5808` (falls back to the next free port)
  - `/assets` and `/assets/*` — bundled assets plus custom uploaded assets
  - `/logs` and `/logs/*` — log files in app-specific `logs` directories
  - `/uploadAsset` — multipart zip upload, including nested asset zips
  - static files from the APK
- Local log file picker (`File` > `Open Log...`) using Android's Storage Access Framework
- `File` > `Set Robot Address...` for live robot connections (defaults to the page host)
- Android WebView file chooser, JS alert/confirm/prompt dialogs, and external link handling

## Limitations

- This is AdvantageScope Lite, not the Electron desktop app. Features omitted from Lite
  (some tab types, log formats, SSH, video download, etc.) are not available.
- The APK is built with a debug signing key and is intended for sideloading/local use.
- Live connections depend on the phone being on the same network as the robot; set the robot address
  from the File menu before connecting.

## Build

Requirements: JDK 17, Android SDK platform 35, build-tools 35.0.0, Node.js 24, and a compiled Lite
web distribution (`ASCOPE_DISTRIBUTION=LITE npm run compile` plus `npm run docs:build-embed`).

```bash
export ANDROID_HOME=/path/to/android-sdk
export ASCOPE_LITE_STATIC=/path/to/AdvantageScope/lite/static
./build.sh
```

The output is `build/AdvantageScope-27.0.0-beta-1-android.apk`.

## License

The Android wrapper is distributed under the same BSD-3-Clause license as AdvantageScope.
See `LICENSE`.
