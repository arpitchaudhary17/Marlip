# Marlip — Android App

WebView wrapper around `marlip__4_.html` that builds into a real Android APK
via GitHub Actions — no laptop, no Android Studio needed.

## What's in here

```
MarlipApp/
├── app/
│   ├── build.gradle                 ← app module config + dependencies
│   ├── src/main/
│   │   ├── AndroidManifest.xml
│   │   ├── assets/index.html        ← your HTML, copied in as-is
│   │   ├── java/com/marlip/app/MainActivity.kt   ← WebView + Play Billing bridge
│   │   └── res/                     ← app icon (from MARLIP_icon.png) + theme
├── .github/workflows/build-apk.yml  ← builds the APK on every push
├── build.gradle, settings.gradle, gradle.properties
└── store/playstore-icon-512.png     ← bonus: 512×512 icon for Play Console later
```

No `gradlew` / `gradle-wrapper.jar` is included on purpose — the GitHub Actions
workflow installs Gradle itself in the cloud, so there's nothing binary to
upload from your phone and nothing that can go "missing" on push.

## Push this to GitHub from Termux

```bash
cd MarlipApp
git init
git add .
git commit -m "Marlip Android app"
git branch -M main
git remote add origin https://<YOUR_GITHUB_USERNAME>:<YOUR_PERSONAL_ACCESS_TOKEN>@github.com/<YOUR_GITHUB_USERNAME>/<YOUR_REPO>.git
git push -u origin main
```

(If the repo already exists with old/partial content, delete it on GitHub and
recreate it empty first — simplest way to avoid merge conflicts from mobile.)

## Get your APK

1. Go to your repo on GitHub → **Actions** tab.
2. Open the latest **Build Marlip APK** run (starts automatically on push).
3. Wait for the green check (first run downloads the Android SDK, so ~5–8 min).
4. Scroll to **Artifacts** → download `marlip-debug-apk` → unzip → `app-debug.apk`.
5. Transfer that APK to your phone and tap to install (allow "install unknown apps" for whatever app you used to open it).

This is a **debug build** — installable and fully testable immediately,
including real Google Play Billing test purchases once you set up products
in Play Console with a license-test account.

## What's already wired up

- `index.html` loads from `file:///android_asset/index.html` inside a
  full-screen WebView — no UI chrome, just your app.
- `window.MarlipNative` bridge is implemented for real using the official
  Play Billing Library (`com.android.billingclient:billing-ktx`), matching
  the exact contract already written into your HTML:
  - `isNativeApp()`, `purchasePremium()`, `purchaseBoostProfile()`,
    `purchaseVerifiedBadge()`, `restorePurchases()`, `getPrice(sku)`
  - Calls back `window.MarlipBillingReady/Error/PurchaseSuccess/PurchasesRestored/PurchasePending/PurchaseFailed/PurchaseCancelled` exactly as your JS expects.
  - `marlip_boost_profile` is treated as consumable (consumed after purchase
    so it can be bought again), `marlip_premium_monthly` (subscription) and
    `marlip_verified_badge` (one-time) are acknowledged, not consumed.
- Back button navigates WebView history before exiting the app.
- File picker (`<input type="file">`) is wired up, so profile-photo uploads
  from the device gallery work inside the WebView.
- App icon = your `MARLIP_icon.png`, generated at all required densities
  (mdpi → xxxhdpi) + a 512×512 copy in `store/` for the Play Store listing.

## Before you publish on Play Store (not needed for testing)

1. Create the 3 in-app products in Play Console with **these exact IDs** (the
   code already expects them):
   - `marlip_premium_monthly` — subscription
   - `marlip_boost_profile` — one-time, consumable
   - `marlip_verified_badge` — one-time, non-consumable
2. You'll need a signed **release** build with your own upload keystore —
   the current `release` build type is intentionally left unsigned so CI
   never fails on missing secrets. Ask me when you're ready and I'll add a
   signing config + a release workflow that pulls the keystore from GitHub
   Secrets.
