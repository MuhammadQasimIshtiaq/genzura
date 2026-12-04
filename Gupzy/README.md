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


## Native app — Phase 1 (v3.0.0)
The app now opens on **native** screens (package `com.gupzy.app.nativeui`, launcher = `NativeMainActivity`):

| Screen | File | Notes |
|---|---|---|
| Login | `NativeMainActivity.kt` | Google (Credential Manager) -> Firebase Auth. The Google token is also handed to the WebView so you are logged in there too. |
| Home | `HomeScreen.kt`, `VideoAdapter.kt` | Same long-video feed as the website (`videos` where `kind == long`), shuffled, endless, pull to refresh. |
| Video player | `PlayerActivity.kt` | Media3 ExoPlayer, fullscreen, channel row, description. Counts the view through the same Worker `/view` as the website. |
| Profile / channel | `ChannelView.kt`, `ChannelActivity.kt` | Avatar, name, subscribers, videos. Log out (also logs the WebView out). |

Still in the WebView (`MainActivity`) until converted: **Reels, Activity (notifications), Chats, Calls, Studio/upload, Search, Settings, Monetization**.
The bottom bar opens those web tabs (`goTab('shortsView')`, `goTab('notifView')`).

NOT in Phase 1 yet: AdMob native ads inside the native Home list (the old `NativeHome.kt` is no longer used), subscribe button, likes, comments, search.

New Gradle dependencies: firebase-auth, firebase-firestore, media3-exoplayer, media3-ui, coil.


## Native ads (Home / Player / Channel) — NEW
`nativeui/Ads.kt` holds every AdMob ad of the native screens. They are real views INSIDE the screens (no WebView overlay), so they scroll,
clip and rotate exactly like the content around them.
- Home feed + other people's channels: native ad card after every 3rd video (max 30 per list). No ad ready yet = row takes no space, it appears when one loads.
- Video player: skippable pre-roll (5 s countdown) inside the player area before the video starts; one ad card under the description.
- Own profile: LARGE_BANNER between the buttons and the videos.
- `Ads.showRewarded(activity) { "earned" | "closed" | "failed" }` is ready for the native Reels phase.
- Debug builds use Google test units, release builds use the real units (same IDs as MainActivity). Logcat tag: ATAds.
- Reels / Activity / calls still run in the WebView (MainActivity) until they are converted, so they keep the old overlay ads for now.


## Native Reels (tab 2) — NEW
`nativeui/ReelsScreen.kt`: vertical pager (RecyclerView + PagerSnapHelper, no extra library), one shared ExoPlayer, loop, tap = pause/play,
double tap or heart = like (same `likes` doc + `likesCount` transaction as the website), share link (`?v=ID`), mute, view counting through the Worker.
- Ads: a native AdMob ad PAGE after every 3 reels (portrait pool in `Ads.kt`). A page is only inserted when an ad is ready, so there is never an empty black page.
  A late ad is inserted a few pages ahead of the viewer. These ads are real pager pages, so they swipe exactly like a reel.
- Comments: 💬 button opens a native bottom sheet (live, same `videos/{id}/comments` data, posts as your channel, +1 commentsCount). `CommentsSheet.kt`.
- Follow / Following button next to the channel name (same `subscriptions` transaction as the website). Hidden on your own reels.
- Not native yet (still on the website side): upload, boost / rewarded boost, comment delete / report. Activity + calls still use the WebView.


## Native Activity tab (phase 5)
- `nativeui/ActivityScreen.kt`: the Activity (notifications) tab is now a native list (same `notifications` collection as the website:
  New / This week / Earlier, Follow back button, tap opens the video / channel). Real AdMob native ad rows sit inside the list
  (one after every 5 rows, max 8) - no WebView overlay. Unread dot on the tab.
- Post-related notifications (like / comment on a *post*) still open the website screen, because posts are not native yet.
- Calls are still in the WebView (WebRTC + Firestore signaling in `index.html`); their ad is still the old overlay banner.

## Native comment delete + report (phase 6)
- Comments sheet: **Delete** on your own comments (and on any comment of your own video), **Report** on other people's comments.
- **Report video**: under the description in the player; **⋮** button in Reels. Same `reports` document and reasons as the website (`ReportDialog.kt`, `Repo.report`).
- Delete lowers `commentsCount` (allowed by the existing Firestore rules).
