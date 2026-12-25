# arrows Adaptive Bar

[日本語](README.md)

A Vector module that switches status bar text and icons between black and white to match the background on the arrows Alpha (M08). It adapts the color engine and settings UI from Galaxy Adaptive Bar to the M08 versions of SystemUI and FjHome.

## Requirements

- arrows Alpha (M08), Android 16 (SDK 36), arm64-v8a
- Vector with libxposed API 102 support
- SystemUI (`com.android.systemui`) and FjHome (`com.fujitsu.mobile_phone.fjhome`) for animation tracking

The minimum SDK is 35. The capture code also supports the Android 17 API. Other devices and OS versions are unverified.

## Installation

1. Install the APK and enable arrows Adaptive Bar in Vector.
2. Select SystemUI and FjHome in the module scope. Reload both processes or restart the device.
3. After the first unlock, open the settings app and turn on the main switch. DexKit discovery can take a while on first use or after an OS update.
4. Check for a SystemUI response on the Status tab. Switch between test backgrounds in the developer tools to check the clock and icons.

Turn off the main switch to restore the original appearance. If crash protection activates, reset it on the Status tab. Without root, tap “Schedule protection reset” and reboot the device. Automatic reloads of SystemUI and FjHome require root and a healthy Vector check. Turn the main switch back on after the reset. If you cannot open settings, disable the module in Vector and restart.

## Features

- **Colors** independently controls the date and clock, notifications, network and status icons, and battery. Choose per-character, per-part or automatic grouping. Adjust the decision algorithm, hysteresis, fade duration and refresh rate. The battery icon and percentage use separate background samples.
- **Display and behavior** lets you hide the battery percentage separately in the status bar and quick panel without changing system settings. Choose letter or monochrome notification icon repair and enable FjHome launch and gesture tracking.
- **Status** provides diagnostics, a copy button, test backgrounds, logging and crash protection reset.
- **Information** includes startup preparation, Material You, automatic/light/dark themes, system/Japanese/English language selection and a license catalog.

## App transitions and recent apps

Turn on **Follow app opening and closing** under **Display & motion**. The status bar moves and scales with the window during stock FjHome launches, home swipes and recent-app switches. It clips to the rounded corners and adapts the clock and icons to the background under the moving bar. The bar fades out as a card shrinks and returns when it expands.

[FjHomeTweaks](https://github.com/ryuya0124/arrows-m08-fjhome-tweaks) works without extra configuration. Tracking follows interrupted launches, swipe reversals and the frontmost visible app during a two-task switch. In the recent-apps view, tracking covers single-task cards.

## Footprint

The settings app uses Android framework widgets for a Material 3 design with Material You wallpaper colors. Its only direct runtime dependencies are libxposed service and DexKit. Once a color transition settles, unchanged backgrounds, items and settings allow the engine to skip color analysis and UI updates.

## Limitations

Adaptive colors operate on the primary display in its natural portrait orientation. Capture pauses while locked or asleep. Secure layers and protected content are excluded, and detected secure screens restore native colors. Saving diagnostic images explicitly enables writing a background crop to the SystemUI cache. FjHome sends only numeric frame data such as position and opacity.

A ROM update may disable individual features when their targets cannot be identified. Samsung charging effects, privacy indicator movement, the Compose battery and the One UI 7 compatibility path depend on components absent from the M08. The network speed indicator is an image tinted with the other status icons, so there is no line spacing adjustment.

## Build

Install JDK 21 and Android SDK Platform 37. Set the SDK location through ANDROID_HOME or local.properties.

```sh
./gradlew testDebugUnitTest assembleDebug assembleRelease
```

APKs are written under `app/build/outputs/apk/`. Release builds use R8 and resource shrinking and remain unsigned when signing properties are absent.

Gradle reads `ARROWS_BAR_SIGNING_PROPS` or the default `~/.android/keystores/arrows-m08-adaptive-statusbar-signing.properties`. The properties are `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. Keep the key and properties outside the repository.

## License

The project uses the [MIT License](LICENSE). Dependency licenses and notices are available in [legal](app/src/main/assets/legal/) and in the settings app.
