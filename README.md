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
- Adaptive workspace layout:
  - Phones use a slide-out sidebar drawer with scrim and menu button
  - Tablets use a docked, resizable sidebar with a collapsible controls panel
  - Short landscape windows automatically switch to a compact toolbar/tab/controls layout
  - The **Android & Touch** section in Preferences can override the sidebar layout
    (Automatic / Drawer / Docked Sidebar) and interface scale (90%–120%)
- Touch and stylus controls:
  - Direct touch panning on line graphs, 2D field, and the timeline
  - Two-finger pinch zoom on line graphs, 2D field, and the timeline (can be disabled)
  - Tap the line graph or timeline to select a time
  - Drag the controls handle or docked sidebar handle with touch or pen; double-tap the
    controls handle to collapse/expand the controls panel
  - Stylus drag from the sidebar adds fields and closes the drawer automatically
  - Stylus hover shows graph/timeline readouts (can be disabled)
  - Balanced light/dark surfaces and larger touch targets throughout
- Dark mode follows the Android system setting, including the system status/navigation bars;
  explicit Light/Dark choices in AdvantageScope preferences are also respected

The AdvantageScope changes live in the fork's `android-lite` branch. They are intentionally
scoped to `html.android-app`, `android-layout-*` classes, and user-agent detection so they can
be rebased on newer upstream releases and do not affect desktop or browser Lite builds.

## Limitations

- This is AdvantageScope Lite, not the Electron desktop app. Features omitted from Lite
  (some tab types, log formats, SSH, video download, etc.) are not available.
- The APK is built with a debug signing key and is intended for sideloading/local use. Each
  GitHub Actions run generates a fresh debug key, so uninstall an older CI test build first if
  Android reports a signature mismatch.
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

The `Build Android APK` GitHub Actions workflow can also build the APK on a clean runner.
Run it manually from the Actions tab; it checks out the fork's `android-lite` branch and
uploads the APK and `SHA256SUMS` as workflow artifacts.

The `Publish APK Release` workflow takes a successful `Build Android APK` run ID, verifies its
checksum, writes `BUILD-INFO.txt`, and uploads the APK/checksums/license to the
`android-v27.0.0-beta-1` prerelease.

## License

The Android wrapper is distributed under the same BSD-3-Clause license as AdvantageScope.
See `LICENSE`.
