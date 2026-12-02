# Gupzy Admin (private app, sirf tumhare liye)

Package: `com.gupzy.admin`. Poora admin panel (Review, Appeals, Monetization, Creators, Revenue, Reports, Promote, Wheel, Blue Tick, Premium, Freeze) is app ke andar hai: `app/src/main/assets/web/index.html`. Public website par ab admin nahi hai.

## Build
Android Studio -> is folder ko open karo -> Build -> Build APK(s). APK sirf apne paas rakho, Play Store par mat daalo.

## Firebase mein ek baar (sign-in ke liye zaroori)
1. Firebase Console -> `arain-tube-672a1` -> Project settings -> Your apps -> Add app -> Android.
2. Package name: `com.gupzy.admin`
3. SHA-1: `F7:85:84:15:AD:1C:40:74:B6:1F:A2:C7:A7:57:1E:6C:FE:08:EE:2A` (wahi araintube.jks)
4. Register karo, 5-10 minute ruko, phir app mein Google se sign in karo (apna admin account).

## Admin panel update karna
Admin code badalna ho to `assets/web/index.html` naya do aur app dobara build karo.
