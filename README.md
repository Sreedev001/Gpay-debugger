# GPay Ledger v2 (Personal Accounting App)

An offline-first Android ledger app that captures payee, amount, date, and custom remarks (e.g., `grocery home`, `hotel food sree`) from Google Pay India receipts.

## What's New in v2
- **Share Sheet + On-Device ML Kit OCR:** Tap **Share** on any Google Pay receipt and choose **GPay Ledger** to extract payee, amount, remark, date, and UPI Ref completely offline—works even when Android blocks Accessibility text on financial screens.
- **Batch Gallery Import:** Tap the gallery icon in the top bar (or the green banner) to import one or multiple receipt screenshots at once.
- **Improved Accessibility Reader:** Strictly ignores GPay Ledger's own windows and reads both `text` and `contentDescription` nodes from Google Pay.

## How to Build the APK
1. Push this folder to your GitHub repository (`main` branch).
2. Open **Actions → Build GPay Ledger APK** and download the `gpay-ledger-debug-apk` artifact.
3. Install `app-debug.apk` over your existing v1 installation (your local SQLite database is preserved).
