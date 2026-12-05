# Shared debug keystore (public, not a secret)

`starpulse-debug.jks` is a **debug-only** signing key committed on purpose. Every
`gradlew assembleDebug` (Android Studio on the Windows laptop, the command line, or
any other machine) signs with it, so all StarPulse debug APKs share one signature
and a new build installs over the old one instead of failing with
"App not installed" / `INSTALL_FAILED_UPDATE_INCOMPATIBLE`.

| | |
| --- | --- |
| File | `android/keystore/starpulse-debug.jks` (PKCS12) |
| Store password | `android` |
| Key alias | `androiddebugkey` |
| Key password | `android` |
| SHA-256 | `39:13:81:E2:2B:66:57:3C:47:40:EC:30:28:D2:23:DB:F9:39:5D:1E:37:8A:A9:2D:D2:26:B3:93:08:13:42:6E` |

Because the password is public, this key proves nothing about who built an APK.
Never use it for a release or Play Store build; create a private key for that and
keep it out of git.

**One-time switch:** APKs built before this key was added were signed with each
machine's own `~/.android/debug.keystore`. Uninstall the old StarPulse app from the
phone once (Settings > Apps > StarPulse QNX > Uninstall, or
`adb uninstall com.starpulse.qnx`), then install the new APK. After that, updates
install over the top. Uninstalling clears the app's saved settings and on-phone logs.
