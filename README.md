# YAMF

Floating freeform windows on Android 13+, as an LSPosed module.

A fork of [reYAMF](https://github.com/JuanArton/reYAMF), which descends from
[YAMFsquared](https://github.com/kaii-lb/YAMFsquared),
[duzhaokun123](https://github.com/duzhaokun123)'s work and
[Mi-FreeForm](https://github.com/sunshine0523/Mi-FreeForm). GPLv3.

## How it works

Every window is its own `VirtualDisplay`, mirrored into a `SurfaceView` inside an
app-process overlay window with a Compose title bar. The Xposed side only creates
displays, moves tasks and injects input; the chrome never runs in system_server.
That split is what keeps scrolling inside a window smooth.

## What is in here

### Window

- Slim title bar: back, app icon and label (label can be hidden), one overflow menu.
- Drag from the title bar or the bottom strip, with fling.
- **Small mode**: per-axis width/height scale, dpi follows the width so the app keeps
  its dp viewport. Enter it from the menu, from a corner drop, or by dragging the window into
  a corner that is configured for Small; leave it with the menu toggle or a tap on the title
  bar.
- **Minimize** (hide, keeps rendering) and **minimize to background** (task parked
  behind the display's home task, activity stops). Hidden windows park themselves on
  screen off.
- **Collapse** to a draggable icon that snaps to a screen side and takes the next free slot
  on that side, so two collapsed windows never stack on one spot. **Pin on top** so a window
  stays above the others.
- **Corner drop actions**: each of the four screen corners has its own action — Default,
  Small, Fullscreen, Minimize, Minimize to background, Pin, Keyboard, Collapse, Close, None.
  The title bar previews the action and vibrates while the finger is inside the zone.
- Resize handle, fullscreen, close.
- Window order is the order the windows were opened: tapping or expanding one does not raise
  it (see `AGENTS.md` — re-adding a window to raise it is exactly what produced the invisible
  window). Pinning raises, and the sidebar's restore brings the last minimized one back.
- Per-orientation size memory; landscape placement (center / left / right / follow the
  sidebar) with an edge margin; window size is clamped to the screen it opens on.
- Rounded corners, animation speed, optional keyboard inside the window.

### Sidebar

- Edge pill: width, height, thickness (up to 16 dp), gap from the screen edge (0 = flush,
  negative = the bar is pushed past the edge and clipped by it),
  transparency, left or right, draggable up and down (position saved per orientation).
- Dock panel: width, height, vertical offset, pinned apps, app picker with search,
  per-window state badges (visible / minimized / parked), extra tools.
- One overlay window. When the panel is closed nothing on screen intercepts touches.
- Double-tap the pill to restore the last minimized window.

### System hooks

- Launch apps straight into a window from recents, the taskbar or a long-press.
- Redirect an intent to an app that already has a window instead of launching it again.
- Input focus follows the window that was touched last.
- Guard for the `InsetsStateController` null-control crash on AOSP 14 (see `AGENTS.md`).

## Requirements

- Android 13+ (API 33).
- LSPosed with libxposed API 102 support (the JingMatrix/Vector build works).
- Module scope: **System Framework**.
- Recommended: enable the YAMF accessibility service. It is a keep-alive only and
  stops the app process from being killed while windows are open.

## Install

1. Download `app-release.apk` from the [`nightly`](../../releases/tag/nightly) release.
2. Uninstall any existing reYAMF/YAMF build first: the signing key differs, so an
   in-place update fails.
3. Install, enable the module in LSPosed, scope it to System Framework, reboot.
4. Enable the YAMF accessibility service (optional, see above).
5. After every update: reboot. The module is bound to the installed APK version.

## Build

CI (`.github/workflows/build.yml`) builds every push to `main` and republishes the
`nightly` release with a signed APK. Locally:

```sh
KEYSTORE_FILE=/path/to/yamf.p12 KEYSTORE_TYPE=PKCS12 \
KEYSTORE_PASSWORD=... KEY_ALIAS=yamf \
./gradlew assembleRelease
```

Without `KEYSTORE_FILE` the release build is debug-signed: installable, but it cannot
update over a previously installed build.

## Source layout

- `app/src/main/java/com/mja/reyamf/manager/` — app process: window chrome
  (`window/AppWindow.kt`), sidebar (`sidebar/`), manager UI, services.
- `app/src/main/java/com/mja/reyamf/xposed/` — system_server side: hooks
  (`hook/`), display and task management (`services/YAMFManager.kt`).
- `docs/SPEC.md`, `docs/ROADMAP.md` — original scope and slice plan.
- `docs/plans/` — per-round design notes.
- `AGENTS.md` — invariants and gotchas that have already cost a debugging session.

## Credits

Window architecture, Xposed hooks and the freeform/display plumbing come from
reYAMF, YAMFsquared, duzhaokun123 and Mi-FreeForm. Licensed GPLv3, same as upstream.
