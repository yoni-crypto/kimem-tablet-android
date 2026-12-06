# Kimem for Android

[Kimem](https://kimem.app) on a restaurant's phones and tablets. Every screen is one of Kimem's own
pages, from one of three places, chosen once on the app's start page:

- **Join the Main**: the Main's pages over the restaurant Wi-Fi (found on the Wi-Fi, or its address typed in).
- **Make this the Main**: Kimem itself runs on this device (node + PGlite, `server/`), works with no
  internet, and sends the day to kimem.app when it can. The others join it.
- **Use kimem.app**: over the internet, no Main.

When the Main stops answering, a bar says so and the app keeps looking for it. App updates come from
kimem.app, downloaded only on Wi-Fi while charging, and kept only if their Ed25519 signature checks
out (`Release.kt`).

Download: [Releases](../../releases/latest). Android 8 or newer.

Built by GitHub Actions on every push (`.github/workflows/apk.yml`); nothing to build locally.
