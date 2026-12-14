# GTekReceipt (native Kotlin)

App name on the phone: **GTek-Recibo**.

Small Android test app for Brazilian NFC-e receipts:

1. **Pick image** from the gallery (or share a photo into the app). The app looks for the QR code with ML Kit
   (whole image → bottom half → top half → 9 overlapping tiles, small parts enlarged), then ZXing as a second opinion.
   It shows the QR it found, the text inside, and what the access key says (state, CNPJ, model, check digit).
2. **Get the SEFAZ data**, two ways: **Direct** (the app downloads the page and, for auto-submit pages like RJ, replays the form POST) or **Browser** (a visible WebView runs the page scripts and the app reads the final HTML). The result shows as text or raw HTML/XML, with notes
   (HTTP status, redirects, charset, item count, CAPTCHA / "not found" / blocked messages).

Everything can be copied. **Copy full report** / **Share report** gives the image info, every QR attempt,
the QR, the request and response headers, the body and any error with its stack trace.

## Build

GitHub Actions builds on demand from the Actions tab: "Build GTekReceipt Android APK" (debug) or "Build GTekReceipt release APK" (optimised).
Download the APK from the run's **Artifacts** (`GTekReceipt-apk`).

Locally: open the folder in Android Studio, or run `./gradlew assembleDebug`.

- Package: `com.gtek.gtekreceipt` (installs next to the Expo app, which is `com.gtek.gtekreciept`).
- Signed with the test key `app/debug.p12` (password `android`) so every CI build installs over the last one.
  It is a public test key: don't use it for a store release.
