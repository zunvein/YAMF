# Spec: YAMF chrome + sidebar rebuild

## Problem

The floating window system in reYAMF is smooth, but its UI is unusable in daily
use: no visible back button, every window action hidden behind a full-screen blur
overlay, and a sidebar made of several always-on overlay windows that steals
touches and opens unreliably.

## Outcome

One APK that keeps reYAMF's window process architecture and ships a chrome and
sidebar that are comfortable to use one-handed.

## Acceptance criteria

1. Every floating window shows a title bar with a back button, the app icon and
   label, and one overflow button.
2. Tapping back sends `KEYCODE_BACK` to that window's display and the app inside
   navigates back one level; on the root screen it behaves as the app decides.
3. The overflow button opens an anchored menu with minimize, fullscreen, collapse
   and close. The full-screen `SuperMenuOverlay` is gone.
4. Dragging the title bar moves the window; fling still works.
5. Swiping from the screen edge opens the sidebar: the panel follows the finger,
   releasing past ~30% keeps it open, otherwise it closes.
6. When closed, the sidebar does not intercept touches anywhere on screen.
7. Long-press an app in the app list pins it to the sidebar; long-press in the
   sidebar removes it.
8. Scrolling inside a floating window is not worse than the reYAMF baseline.
9. No crash on rotation, with two windows open, or after minimize/restore.

## Non-goals

- Reworking auto-DPI.
- RtL layout.
- Multi-user changes.
- Redesigning the manager app settings screen.
- New third-party dependencies.

## Risks

- Package id stays `com.mja.reyamf`, so the APK cannot coexist with reYAMF and
  cannot update over a build signed with a different key. Uninstall first.
- Hidden-API reflection (`setDisplayId`, `injectInputEvent`) differs across
  Android versions; owner device is Android 14.
- R8 minifies release builds; reflection targets need proguard rules.

## Verify

- CI: `./gradlew assembleRelease` green, APK uploaded.
- On device: install, enable module, open two windows, scroll a long list inside
  a window, tap back, open the sidebar, pin and unpin an app, rotate.
- Frame stats: `adb shell dumpsys gfxinfo com.mja.reyamf framestats` before and
  after chrome changes; jank percentage must not regress.
