# Kimem Tablet for Android

The Android app around [Kimem](https://kimem.app)'s restaurant app for tablets: a full-screen WebView
running the Kimem web app, plus what a browser can't do: a small server on the restaurant Wi-Fi on the
main tablet, finding it from the staff tablets, staying awake, and updating without the Play Store.

The web app itself is built elsewhere and published, signed, to kimem.app; every build here puts the
newest one inside the APK, and installed tablets update it from kimem.app. Files are kept only if
their Ed25519 signature checks out (`Release.kt`).

Download: [Releases](../../releases/latest). Android 8 or newer.

Built by GitHub Actions on every push (`.github/workflows/apk.yml`); nothing to build locally.
