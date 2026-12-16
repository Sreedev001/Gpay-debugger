# GPay Ledger (Personal Accounting App)

An offline-first Android ledger app that uses an Android `AccessibilityService` to capture payee, amount, date, and custom remarks (e.g., `grocery home`) from completed Google Pay India receipt screens.

## Features
- **Auto-Capture from Google Pay:** Reads completed receipt screens (`com.google.android.apps.nbu.paisa.user`) and logs Payee, Amount, Remark, Date, and UPI Ref.
- **Smart Deduplication:** Viewing the same receipt multiple times won't create duplicate entries.
- **Auto-Categorization:** Maps remarks/payees to categories (Groceries, Fuel, Food, Bills & Utilities, Medical, Travel, Home, General).
- **Manual Entry & Editing:** Tap `+` to log cash expenses, or tap any transaction to edit/delete.
- **CSV Export:** One-tap CSV export via the Android Share Sheet.
- **Built-in Debug Log:** Tap the bug icon in the top bar to see the exact text nodes read from Google Pay without needing Logcat.

## How to Build the APK

### Option A: GitHub Actions (No Android Studio needed)
1. Create a new private GitHub repository and push this folder to `main`.
2. Open the **Actions** tab -> **Build GPay Ledger APK** -> download the `gpay-ledger-debug-apk` artifact.

### Option B: Local Build (Android Studio / Linux)
1. Open this folder in Android Studio, let Gradle sync, and click **Run** (or **Build > Build APK(s)**).
2. Or run `gradle assembleDebug` if Gradle 8.9 and Android SDK 35 are installed.

## First-Time Setup on Your Phone
1. Install `app-debug.apk`.
2. If Android blocks Accessibility for sideloaded apps:
   - Go to **Settings > Apps > GPay Ledger > ⋮ (top right) > Allow restricted settings**.
   - *(Note: If Google Advanced Protection is enabled on Android 16+, third-party accessibility services may be restricted.)*
3. Open **GPay Ledger**, tap the orange banner, and enable **GPay Remark Reader** under **Installed apps**.
4. Open any completed Google Pay transaction (like your `grocery home` receipt) — it will be captured automatically.
