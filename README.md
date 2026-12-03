# YAMF — floating windows, rebuilt

A personal fork of [reYAMF](https://github.com/JuanArton/reYAMF) (itself a fork of
[YAMFsquared](https://github.com/kaii-lb/YAMFsquared), by way of
[duzhaokun123](https://github.com/duzhaokun123)'s work and
[Mi-FreeForm](https://github.com/sunshine0523/Mi-FreeForm)).

Licensed GPLv3, same as upstream. It is a fork, not a rewrite: the window process
architecture is reYAMF's.

## Why this fork exists

reYAMF's floating windows are smooth because the window UI runs in the app's own
process and motion events are queued to a background thread before injection
(`manager/window/AppWindow.kt`). Its chrome is the problem: there is no back
button at all, every window action is hidden behind a full-screen blur menu, and
the sidebar is a pile of separate always-on overlay windows that eats touches.

This fork keeps the process architecture and rebuilds the chrome and the sidebar:

- always-visible back button in a slim title bar
- one overflow menu, anchored, instead of a full-screen overlay
- sidebar rewritten as a single window that follows the finger and gets out of
  the way when closed
- dead 20dp edge strips (`leftBackGesture` / `rightBackGesture`) removed

See `docs/SPEC.md` for the acceptance criteria and `docs/ROADMAP.md` for the
slice order.

## Requirements

- Android 13+ (API 33)
- LSPosed with libxposed API 102 support (JingMatrix/Vector build works)
- The accessibility service enabled

## Install

1. Download the APK from the `nightly` release (or the `yamf-apk` artifact).
2. Uninstall any existing reYAMF/YAMF build first — the signing key differs, so an
   in-place update fails.
3. Install, enable the module in LSPosed, scope it to System Framework, reboot.
4. Enable the YAMF accessibility service.

## Build

CI builds every push to `main` (`.github/workflows/build.yml`) and republishes
the `nightly` release. Locally:

```sh
KEYSTORE_FILE=/path/to/yamf.p12 KEYSTORE_TYPE=PKCS12 \
KEYSTORE_PASSWORD=... KEY_ALIAS=yamf \
./gradlew assembleRelease
```

Without `KEYSTORE_FILE` the release build is debug-signed, which is installable
but cannot update over a previously installed build.

## Upstream credit

Window architecture, Xposed hooks, and the whole freeform/display plumbing come
from reYAMF / YAMFsquared / duzhaokun123 / Mi-FreeForm.
