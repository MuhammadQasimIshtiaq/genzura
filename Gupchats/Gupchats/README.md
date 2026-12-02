# Gupchats (Android)

Android Studio project for the Gupchats app. The chat screens live in your website folder `gupchats/`
(inside the web zip). This app is the Android shell: WebView + Google sign-in + back button.

## Steps (one time)
1. **Publish the web zip first** (it contains `gupchats/index.html`) and **publish the new `firestore.rules`**.
   Open `https://gupzy.com/gupchats/` in a browser: you should see the Gupchats login screen.
   If your site is on another domain, change `GUPCHATS_URL` in `app/build.gradle.kts`.
2. **Firebase Console → Project settings → Your apps → Add app → Android**
   - Package name: `com.gupzy.chats`
   - SHA-1: in Android Studio open the Gradle panel → `Gupchats > app > Tasks > android > signingReport`, copy the SHA-1
     (debug SHA-1 for testing; later add the release one too).
3. **Web client ID**: already added in `strings.xml` (nothing to do).
   *Web client ID* and paste it into `app/src/main/res/values/strings.xml` (`web_client_id`).
4. Open this folder in Android Studio (Hedgehog or newer, JDK 17) → wait for Gradle sync → Build → Build APK(s).

## Push notifications (new in 1.1)
1. Firebase Console -> Project settings -> Your apps -> your Android app `com.gupzy.chats`
   (you already added it for Google sign-in) -> download **google-services.json** and put it in `app/`
   (next to `app/build.gradle.kts`). Without that file the app still builds, only push is off.
2. Re-deploy the Cloudflare worker (`worker/genzura-worker-all.js` from the web zip) - it now knows the `gcmessage` push.
3. Publish the new `firestore.rules` and the web zip (the chat screen lives in `gupchats/index.html`).
4. Rebuild the app. On first start it asks for the notification permission.
   Notifications say "<name> sent you a message" (the text itself is encrypted, the server never sees it).

## What the app does now
- Photos and voice messages (end-to-end encrypted; the file is encrypted on the phone before upload).
  The app asks for the microphone the first time you record a voice message.
- Stories (same stories as Gupzy) and the green online dot / "Last seen". Can be turned off in Settings & privacy.
- Chat backup: set a backup password once (Settings & privacy). After reinstalling the app or on a second phone,
  sign in and enter the password to read your old messages again.

## Notes
- Chats are end-to-end encrypted with a key that is created on the phone. Without a backup password, uninstalling the app
  or clearing its data means older messages cannot be read again. With the backup, they can.
- Two people can chat only if they follow each other (same rule as Gupzy).
