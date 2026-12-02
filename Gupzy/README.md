# Gupzy — Android wrapper with AdMob native reels ads

This is an Android Studio project that loads your website (`gupzy.com`) in a WebView and, wherever the reels feed
has an "AdMob" slot, places a REAL AdMob Native Ad on top of it, moving in sync with the scroll. The web
Adsterra/Hilltop/ExoClick slides stay as they are; the website itself is unchanged (only one extra ad type was
added, which is only active when the page runs inside this wrapper).

## Change these 3 things before building

1. **`app/src/main/res/values/strings.xml`** → replace `site_url` with your live/final website URL.

2. **`app/src/main/AndroidManifest.xml`** → `com.google.android.gms.ads.APPLICATION_ID` is currently Google's
   **test App ID** (`ca-app-pub-3940256099942544~3347511713`). Replace it with the real **App ID** from your AdMob
   dashboard — the one with a `~` (tilde), not the `/` **ad unit ID**.
   You can find it in the AdMob dashboard → Apps → Gupzy → App settings.

3. **`MainActivity.kt`** (near the top, line ~24) → `AD_UNIT_ID` is currently a test unit. Replace it with the real
   ad unit from your screenshot:
   ```
   ca-app-pub-7406732684304613/8248251526
   ```

## Why are test unit IDs used?

So the project builds and shows Google test ads right away with no setup — this way you never send invalid
traffic/clicks to your real account while developing/testing (which can get an AdMob account banned).
**Before releasing on the Play Store, replace the 2 IDs above with your real values.**

## Icon
`res/mipmap-*/ic_launcher.png` is currently a simple placeholder (red box + "A"). Put your real logo in with the
Android Studio **Image Asset** wizard (right-click `res` → New → Image Asset).

## Build
```
In Android Studio choose "Open", select this folder → let Gradle sync finish → Run.
```

## How it works (technical)
- In the reels ad rotation inside `index.html` a new "AdMob" slot type was added. It is only active when
  `window.AndroidAdBridge` exists (that is, only inside this Android app — in a normal browser the slot is skipped
  and the other 3 networks work as usual).
- The slot is an empty/transparent `<div>` whose screen position the JS keeps sending to Android every frame via
  `AndroidAdBridge.updateAdRect(...)`.
- `MainActivity.kt` places a real `NativeAdView` (AdMob's real native ad) at that position ON TOP of the WebView, in a
  separate overlay layer, at the exact size/position — so while scrolling it looks just like a reel, but the ad
  content comes 100% from the native Android SDK (policy-compliant, real impressions/clicks can be tracked).

## Ads debug guide (if ads do not show)
- When you **Run** from Android Studio (debug build) the app uses Google's **test ad unit** — an ad should always show.
  If a test ad shows, the code is fine. If even the test ad does not show, filter Logcat with `tag:ATAds` and read the error.
- A **signed release APK / Play Store build** uses the real ad unit (`.../8248251526`).
- Logcat error `code=3` (NO_FILL) = Google has no ad right now / a new unit is warming up (1-24 hours, sometimes longer).
- Never click on real ads yourself (the account can be banned).

## Screen Cast (native, Android)
- `ScreenCastService.kt`: foreground service (mediaProjection) that captures the screen and holds the WebRTC peers.
- Signaling (Firestore offer/answer/ICE) stays in the website; `MainActivity.LiveBridge` ("AndroidLive") connects the two.
- First Gradle sync downloads `io.getstream:stream-webrtc-android` (large) — needs internet.
- Logcat tag: `ATScreenCast`. Mic audio only (no in-game audio).


## Push notifications (native FCM) — SETUP NEEDED
1. Firebase Console → project `arain-tube-672a1` → Project settings → **Add app → Android**.
   Package name: `com.gupzy.app`. Download **google-services.json** and put it in `app/` (next to `app/build.gradle`).
2. Gradle sync → Run. (Without the file the app still builds, only push is off.)
3. The website (deployed on Netlify, new Gupzy-netlify.zip) saves the phone's FCM token into `fcmTokens`;
   the existing Netlify `push` function sends to it. Messages stay generic ("sent you a message"), so E2EE is not affected.

## Permissions
First launch asks for Notifications, Microphone and Camera. The website's "Permissions" sheet also works inside the app
(`window.AndroidPush`) and opens Android Settings if a permission was refused permanently.

## TURN
The website fetches TURN credentials from `/.netlify/functions/turn` (ExpressTURN) and also gives them to the native
screen-cast service (`AndroidLive.setIceServers`), so live/screen-cast works across different networks.

## E2EE
Runs inside the website (WebCrypto + IndexedDB in the WebView) — nothing extra needed in the app. Do not "Clear data"
for the app, that deletes the local encryption keys.
