# Plan — two minimize modes + a Small window preset

Date: 2026-12-04
Status: proposal, waiting for owner decisions
HEAD at planning time: `0376c29`

## Why

**1. "Minimize" means one thing for every app.**
`AppWindow.hideWindow()` (`manager/window/AppWindow.kt:817`) only sets `alpha = 0` and
`FLAG_NOT_TOUCHABLE`. The VirtualDisplay, its surface and the app process keep running at
full size, so the app keeps drawing frames. That is exactly what the owner wants for
Instagram reels while AFK, and exactly what he does not want for Spotify: the app never
really goes to the background, so it keeps burning frames and holding foreground state.

**2. Resizing reflows the UI ("the quirk").**
The VirtualDisplay dpi is derived from the window's *physical* size:
`calculateDpi(w, h, calculateScreenInches(w, h)) - reduceDpiFor(orientation)`
(`AppWindow.kt:1004`, `:1048`, `YAMFManager.kt:415`, `:570`). Shrinking the window shrinks
the dp viewport, so the app re-lays-out into a cramped layout. The owner wants a smaller
window that shows the *same* layout, just scaled down.

Evidence from `/data/system/reYAMF.log`:
`resizeVirtualDisplay display=2 448x397@171 -> 403x750@151` — the dpi moves with the
window, so 448x397@171 is a 419x371 dp viewport.

---

## Feature A — "Minimize" (keep running) vs "Minimize to background"

### Behaviour
- **Minimize** (existing): window disappears, app keeps running and drawing. Unchanged.
- **Minimize to background** (new): window disappears **and** the app task really leaves
  the foreground. The activity is stopped, nothing is drawn, audio keeps playing through
  the app's own foreground service (Spotify, podcast apps). Restoring returns to the same
  activity state (no cold relaunch).

### Mechanism (system_server, `YAMFManager`)
- Background: take the visible root task on the display (`getTopRootTask(displayId)`),
  then `callMethod(task, "moveToBack", "yamf", null)`. `invokeMethod` resolves by
  name + argument count, so the second parameter type (`TaskFragment` in Android 14) does
  not matter. Save `taskId` in `VirtualDisplaySession`.
- Restore: `callMethod(task, "moveToFront", "yamf", null)` on the saved task.
- Both methods exist in this ROM's `services.jar` (`classes3.dex` contains `moveToBack`,
  `moveToFront`, and the already-working `setWindowingMode`). Same reflection style as
  `moveTaskToMainDisplay` (`YAMFManager.kt:951`).
- Moving to back reveals the display's home task (every VD gets one, see AGENTS.md), which
  is what stops the app. Verify with a delayed log: `taskId/visible` for every root task
  600 ms after the move. The app task must show `visible=false`.
- While `backgrounded`, skip `notifyTaskUpdated` for that display so the launcher does not
  overwrite the window's title/icon/colors.

### Restore path
`createWindowUserspace` (`YAMFManager.kt:696`) already finds the display and calls
`onRestoreRequested` + `moveToTop`. Add: `AppWindow.showWindow()` asks the service to bring
the saved task to front before un-hiding. If the launcher is visible for a frame or two
while the activity resumes, add a ~120 ms delay before showing the window (measure first,
do not guess).

### Failure modes
- Reflection missing on a future ROM → log and return `false`; the window falls back to a
  plain hide (today's behaviour). No crash, no lost window.
- `moveToBack` succeeds but the app stays visible (no home task below) → the delayed log
  proves it; fallback plan B is `removeTask` + remember the launch intent (restore =
  relaunch into the same VD, activity state lost). Only if needed.
- App has no media service → it simply stops. That is correct backgrounding; the menu label
  must say so.

### Acceptance
- IG reels playing, tap **Minimize to background** → window gone, reels stop, log shows
  `backgroundTask ... ok=true` and `task ... visible=false`.
- Spotify playing, game fullscreen, tap **Minimize to background** → window gone, music
  keeps playing.
- Tap Spotify in the sidebar → same window, Spotify UI (not the launcher), playback
  uninterrupted.
- Old **Minimize** still keeps IG reels audible.

---

## Feature B — "Small" (same layout, smaller window)

### Design
Small is a per-window toggle that multiplies **both** the window's pixel size and the
VirtualDisplay dpi by the same factor:

```
small:  w' = w * s      h' = h * s      dpi' = dpi * s      (s = 0.65 default)
```

Because px and dpi scale together, the app's dp viewport is unchanged, so it lays out the
exact same UI — it is only rendered smaller. This is the difference from a normal resize,
which keeps dpi ~fixed and shrinks the dp viewport (the "scuffed" layout).

- Implement `dpiFor(wPx, hPx)` in `AppWindow`: when `smallMode`, return
  `round(smallBaseDpi * wPx / smallBasePx)`; otherwise the existing formula. Route the six
  existing dpi call sites through it (`onResizeEnd`, `surfaceChanged`,
  `onSurfaceTextureSizeChanged`, `rotate`, `resetWindow`, ...).
- Entering: remember content dp + current dpi, set `previewWidthDp/HeightDp *= s`, animate
  the layout size, then resize the VD once (same pattern as `rotate`).
- Leaving: divide by `s`, resize with the normal formula.
- Manual resize while Small is on: scale both axes by the same factor (aspect-locked) so the
  dp viewport stays exact and the UI never reflows.
- Phone rotation: exits Small (the new orientation uses its normal stored size). Simple and
  predictable; revisit if the owner rotates often while gaming.
- dpi clamp: never go below 96 (below ldpi some apps misbehave); log when the clamp bites.
- UI: a `Small` item in the three-dot menu, with a check mark while active.

### Gesture — PiP-style corner snap (owner request)

- Drag the window into one of the four screen corners and release within ~64 dp of it →
  snap to that corner and enter Small in one motion. Cancel the fling when this fires.
- Tap the title bar while Small → back to the normal size, grown from the current corner and
  clamped to the screen. (A tap, not a drag: `handleBarTouch` already separates them with
  `isDraggingBar` + `touchSlop`.)
- The menu item stays as the discoverable path; the gesture is the fast path.
- Only fires when not already Small, and only on a real drag.
- Log `small: corner snap x=... y=...` so the threshold can be tuned from the log.

### Risks
- Apps that cache `DisplayMetrics` at startup (React Native: Discord, Rain) may misrender
  after a density change. Reversible; document it.
- Below 120 dpi the resource bucket changes (mdpi/ldpi assets). Slightly softer, acceptable.
- The window chrome (title bar) keeps its normal size, so it is proportionally larger in
  Small. Buttons stay legible/tappable — intentional.

### Acceptance
- IG landscape, tap **Small** → window ~65 % in both axes, identical layout (same header,
  same feed, same relative positions), no reflow, log shows the new dpi ≈ 0.65 × old.
- Tap **Small** again → previous size and dpi restored.
- Drag-resize while Small → window scales, layout stays proportional.
- Rotate phone → Small off, window uses its normal size for the new orientation.

---

## Later use cases (ranked, updated 2026-12-04)

1. **Sidebar window badge** — one small indicator on the app icon in the sidebar: window
   visible / minimized (still rendering) / backgrounded. Queried when the sidebar opens, so
   it is fresh every time. This absorbs the earlier "dots" and "playing badge" ideas; the
   media-playing refinement comes after the base badge (needs MediaSessionManager).
2. **Auto-background minimized windows when the screen turns off** — owner approved.
3. **Small-scale slider in Settings** — owner approved; `SettingScreen.kt` already has
   sliders. Ship 0.65 as the constant first, add the slider in a later slice.
4. **Per-app minimize memory** — Spotify always background, IG always keep-running. Not
   requested yet; offer after A+B.
5. **Media-session "playing" refinement** of the sidebar badge.

Dropped: per-app Small memory (owner prefers manual control + the corner gesture).

Not planned: freezing the process (would kill audio), scaling the window chrome.

---

## Slices

| # | Scope | Files | Est. diff |
|---|-------|-------|-----------|
| A | background minimize + restore | `IWindowClient.aidl`, `IYAMFManager.aidl`, `YAMFManagerProxy.kt`, `WindowService.kt`, `YAMFManager.kt`, `AppWindow.kt`, `AppWindowScreen.kt`, `strings.xml` | ~180 lines |
| B | Small toggle + corner gesture | `AppWindow.kt`, `AppWindowScreen.kt`, `Config.kt`, `strings.xml` | ~200 lines |

One build per slice, CI only, then install + test on the phone and read
`/data/system/reYAMF.log`. No Gradle on the VPS.

## Verify
- CI: `gh run list --repo zunvein/YAMF --limit 1 --workflow build.yml`
- APK: https://github.com/zunvein/YAMF/releases/tag/nightly
- Log: `grep -E 'backgroundTask|restoreTask|resizeVirtualDisplay|task moved to front' /data/system/reYAMF.log`
- Live state: `dumpsys activity activities | grep -E 'Display #|Task\{'`

## Decisions (owner, 2026-12-04)
1. Small scale 0.65 for v1, slider later. **Approved.**
2. Per-app Small memory: **dropped** (manual control + corner gesture).
3. Corner-drag gesture + tap-bar-to-restore: **approved**.
4. Auto-background on screen off: **approved**, later slice.
5. Sidebar window badge: **approved in principle**, later slice.
6. Menu placement: two items in the three-dot menu (recommendation, no objection yet).

## Round 2 (e7162e5) — soft reboot fix + per-axis Small

### Evidence (dropbox on the phone, 2026-12-04 17:37)
- `system_server_crash@1796377028608.txt`: RuntimeException "Adding window failed" while
  ErrorDialogController showed the SystemUI crash dialog; cause =
  `InsetsStateController$1.notifyInsetsControlChanged` NPE (`control.getType()` on null).
- `data_app_crash@...` (com.mja.reyamf): same NPE returned through `IWindowSession.remove`
  during `onDestroy` -> `removeView(composeView)`.
- `system_app_crash@...` (com.android.systemui): same NPE through `IWindowSession.relayout`.
- 18:09 SYSTEM_RESTART has no crash file: that was the install soft reboot, not a crash.

### Root cause
`InsetsStateController.getControlsForDispatch()` can return an array with null entries (a
provider mapped to a target whose control was already cleared). The empty IME control target
dereferences every element, and `notifyPendingInsetsControlChanged()` runs inline when no
surface transaction is pending, so the NPE surfaces in the caller's binder call. When it lands
on the UI thread (crash dialog addWindow) it kills system_server = soft reboot.

Two bugs of ours made the state worse:
- `destroyWindow()` called `removeTask()` on the display's own home task -> ATMS NPE,
  half-finished removal.
- `restoreTask()` called the two-arg `Task.moveToFront(reason, null)`, which is stripped on
  this ROM, so restore never moved anything.

### Slices
1. HookSystem: filter null controls out of `getControlsForDispatch`, keep the array type.
2. YAMFManager: skip activity types 2 (home) and 3 (recents) in destroyWindow; log
   `activityType=`; one-arg moveToFront + ActivityManager.moveTaskToFront fallback.
3. AppWindow/Config/Settings: `smallWindowWidthScale` + `smallWindowHeightScale` (0 = unset,
   falls back to the legacy single scale), dpi follows the width.
4. AppWindow: `clampSizeToScreen()` for creation and rotation (landscape default 400dp was
   taller than the 360dp landscape screen).

### Acceptance
- Close a window while the launcher is behind it: no soft reboot; log shows
  `is home/recents, leaving it` and `InsetsStateController guard installed`.
- Small with width 65% / height 45% in landscape: window shorter, text the same size.
- Rotate to landscape with a 400dp remembered height: window fits the screen.
