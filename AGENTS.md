# YAMF (fork of reYAMF)

LSPosed module: floating freeform windows on Android 13+. Kotlin, Compose for the
window chrome, Views for the app list, Hilt + Room in the manager app.

## Run / verify

- Build: `./gradlew assembleRelease` (CI: `.github/workflows/build.yml`, JDK 17, SDK 37)
- Unit tests: `./gradlew testDebugUnitTest` (CI runs it before the APK). Pure JVM only.
- Device check: install, enable module in LSPosed (scope: System Framework),
  reboot, open a window, scroll inside it, tap back, open sidebar, rotate.

## Invariants

- The window UI MUST run in the app process (`WindowService` / `AppWindow`), never
  in the hooked system_server process. That split is the whole reason scrolling is
  smooth; moving it back reintroduces jank.
- Every motion event goes through `injectionChannel` and is injected on the IO
  coroutine. Never call `injectInputEvent` on the main thread.
- Overlay windows that are closed must be removed or made non-touchable. An
  always-on invisible strip eats touches and blocks permission dialogs.
- `mutate`-style helpers are not used here; Room writes go through the repository.
- The sidebar menu overlay (`SidebarMenuService`) is focusable on purpose: the app
  picker's search field needs the IME. Do not re-add `FLAG_NOT_FOCUSABLE`; the
  full-screen scrim already consumes every touch.
- Window orientation follows the **default display** (`WindowService`'s
  DisplayManager listener), not the VirtualDisplay. Each `AppWindow` keeps its own
  size per orientation; rotating swaps to it and resizes the VirtualDisplay once.
- A window's shape is pinned by `orientationLock` (0 auto, 1 landscape, 2 portrait), passed
  in the `onWindowCreated` bundle. `YAMFManager.windowLockFor` derives it from the launched
  activity's `screenOrientation`; the Rotate menu item sets it by hand. A locked window
  ignores the phone rotation for its size and only re-clamps. A fixed-landscape app must get
  a landscape-shaped VirtualDisplay at creation, never a portrait one.
- `orientation` records the phone rotation at creation, so it can disagree with the window's
  shape (the landscape slot is 210x400). Rotate and `setRequestedOrientation` must compare
  against the window's real shape (`WindowOrientation.shapeOf`), never `orientation`: the
  phone-keyed Rotate made the first tap in landscape reshape to portrait again (same shape,
  re-centred, app re-flowed at the other dpi) and only the second tap rotated the window.
- A task that leaves a VirtualDisplay for display 0 must end up fullscreen
  (`moveTaskToMainDisplay`). `moveRootTaskToDisplay` alone keeps the freeform mode
  and strands the app as a floating-sized window with no chrome; the launcher then
  reuses that task and the app stops opening normally.
- Closing a window must never `removeTask()` the display's own home/recents task. That task
  has no base intent, ATMS throws an NPE on it, and the half-finished removal leaves the
  display's insets state inconsistent. `destroyWindow` skips activity types 2 and 3 and lets
  the display release finish them.
- Small mode scales pixels and dpi together: `dpiFor()` follows the width, so the app keeps
  its dp width and only its dp height changes when the width and height scales differ.
- Corner snap is decided by the **finger** inside a 72dp square at a screen corner
  (`WindowGeometry.cornerTarget`), and only while the window is expanded. Judging it from the
  window's clamp range (`|params.x| >= maxX - margin`) is always true for a window as large as
  the screen, so every drag that reached an edge used to shrink it, and the collapsed icon
  inherited the same path.
- Window z-order is add order, so raising a window means `removeViewImmediate` + `addView`.
  Do not do that to raise a window on this ROM — read the ghost-window gotcha first. Expand,
  `onTopDisplayChanged` and `moveToTop` deliberately do **not** re-add any more; only pinning
  (`WindowService.raisePinnedWindows()`) and the sidebar's restore still re-add.

## Gotchas

- `ATMS.startActivityFromRecents` (the system recents) moves the task to the caller's display:
  a windowed app opened from recents went fullscreen and left the window showing its display's
  home. `ActivityStarterHook` aborts that call for a task in `taskDisplayMap` and restores the
  window instead. Do not remove the hook without reproducing the fullscreen bug first.
- `ActivityRecord.setRequestedOrientation` is swallowed for an activity on a YAMF display and
  the window is reshaped instead. Letting it through rotates the VirtualDisplay: the content is
  rotated inside the surface while the injected touches stay in the old space (YouTube
  fullscreen: landscape picture, portrait touches). The display rotation must stay 0.
- `createWindow` forces the window shape only for an activity that declares LANDSCAPE or
  PORTRAIT. AUTO/LOCKED use the configured slot as-is: this phone's landscape slot is 210x400
  (portrait-shaped) on purpose, and swapping it made every app open horizontal in landscape.
- `VirtualDisplay.resize()` throws `IllegalArgumentException` for a non-positive size, and the
  throw runs on the system_server main thread: one zero frame from the window process
  soft-rebooted the phone. `YAMFManager.resizeVirtualDisplay` rejects `<= 0` and wraps the call;
  `applyVirtualDisplaySize` refuses to send it. Do not remove either guard.
- Do not host an activity of the window process on a VirtualDisplay. `DisplayHomeActivity` on
  the VD made the process' resources follow the VD (`screen=720x1445` became the VD size), so
  every geometry calculation used the window's own size and shrank it to zero. The display's
  home stays `com.android.launcher3`.
- The manager and the window process must agree on the first size: the manager fits the
  default to the screen (`WindowOrientation.fitInto`) and passes width/height in the bundle;
  `AppWindow` uses the bundle instead of recomputing. Clamping the two axes independently
  turns a 16:9 landscape window on a portrait screen into a square.

- **Re-adding an overlay to raise it can leave an invisible window that eats every tap.**
  `dumpsys window windows` then shows the right `mAttrs` next to `mRelayoutCalled=false`,
  `mLayoutSeq=-1`, `mHaveFrame=false`, `mHasSurface=false`, and the next `addView` of that same
  view fails with `has already been added to the window manager`. The app inside keeps running
  (audio plays, injected touches still scroll it) while nothing is drawn, because the window
  never got a surface. Two re-adds 91 ms apart (expand + `onTopDisplayChanged`) triggered it
  reliably. The fix was to stop re-adding: expand only resizes. If a raise is ever needed again,
  check dumpsys after the re-add, and keep every TextureView surface callback exception-proof —
  a throw inside `doDie()`'s detach aborts `WindowManagerGlobal.doRemoveView()` and poisons the
  view for the rest of the process' life.
- Window order is creation order now. The expanded window can sit under the other one; that is
  the deliberate trade for the ghost above, not a bug to "fix" by re-adding.
- `ActivityStarterHook` must not redirect a launch whose source activity already
  lives on the target display. Aborting it cancels `startActivityForResult` and
  drops the caller task and its `ActivityOptions`; that is why taps on Instagram
  story tags used to do nothing.
- Every VirtualDisplay gets a system home task, and the launch that creates it
  carries `android.intent.category.SECONDARY_HOME`, not `CATEGORY_HOME`. Redirecting
  it puts the launcher on top of an existing window ("my Instagram window became
  launcher3"). Skip both categories.
- Logcat on the test phone keeps only `APM_AudioPolicyManager` lines, and LSPosed's
  module log is empty there. `log()` mirrors every line to `/data/system/reYAMF.log`
  (root-readable, 512 KB with one rotation, module version on the first line).
  Read that file instead of guessing; it is the only working evidence channel.
- `resolveActivity(CATEGORY_HOME)` is useless on the test phone: it has two home
  apps (Flower and the itel Quickstep launcher), so the resolver answers instead.
- `KEYCODE_BACK` / `KEYCODE_HOME` injection needs `setDisplayId` via reflection;
  the field is hidden API, so a wrong `argTypes` silently no-ops.
- Release builds are minified. New reflection targets need a proguard keep rule.
- `Task.moveToFront(String)` is package-private and the two-argument overload is gone on this
  ROM; `callMethod(task, "moveToFront", reason)` with exactly one argument is the working one.
- `InsetsStateController.getControlsForDispatch()` can return an array with null entries. The
  empty IME control target dereferences them inside WindowManagerService, so the NPE reaches
  the caller (`IWindowSession.relayout`/`remove`) or, from the crash dialog's `addWindow` on
  the UI thread, kills system_server and soft-reboots the phone. `HookSystem` filters the
  nulls; the log line is `insets: dropped N null control(s)`.
- A landscape window can be taller than the landscape screen (defaults, or a size remembered
  from portrait). `clampSizeToScreen()` caps it against the Display's current size, which
  follows the rotation before the app's own resources do.
- `WindowService`'s DisplayListener fires on every configuration change of the default display,
  including the IME opening for the sidebar search. `AppWindow.rotate()` must return on a
  repeated rotation *before* it touches Small, or the window jumps back to full size whenever
  the keyboard appears.
- A window with `Gravity.NO_GRAVITY` is laid out **centred**, and `params.x/y` are offsets from
  the middle of the screen (same as `Gravity.CENTER`). The edge pill only looked edge-anchored
  because it asked for `x = ±100000` and WindowManager clamped that back into the display.
  `FLAG_LAYOUT_NO_LIMITS` removes the clamp, so the pill now computes its own centred x and
  clamps its own y range.
- The pill bar is drawn inside a window whose edge is the physical screen edge, so there is no
  room below "flush": a negative margin is stored as `sidebarPillOverhang` and drawn by clipping
  a full-width bar to `thickness - overhang` from the inner side, which reads as a flat cut
  against the bezel. The bar is square on the outside and rounded on the inside: a rounded cap
  can never sit flush with the screen edge. Keep `-1` in `sidebarPillMargin` as the "unset"
  marker.
- `startService` on a running `SidebarService` does not re-run `initSidebar`: `onStartCommand`
  returns while `isServiceRunning` is true, so the pill keeps the config it booted with and every
  slider looks dead. A real restart is `stopService` -> wait -> `startService` (see
  `MainViewModel.restartSidebar`).
- The module in system_server is loaded at boot, so `YAMFManager` can be running an older
  `Config` class than the freshly installed APK. `getConfigJson()` must return the raw
  `configJson`, never `gson.toJson(config)`, or every field added by a newer APK is silently
  dropped until the next reboot. The manager process keeps `LiveConfig.json` for the pill and
  the dock, which run in that same process and must read it before the binder.
- `resources.displayMetrics` in a service is the **app area**, not the screen: on this phone in
  landscape it is 1445x720 while the display is 1600x720 (camera cutout 80 px + nav bar 75 px).
  Placing an overlay from it leaves a gap after the notch. Use `Display.getRealSize()` for
  anything that has to sit flush with the physical edge.
- A WRAP_CONTENT overlay is re-fitted by the system bars unless it opts out: the edge pill
  needs `fitInsetsTypes = 0` + `SOFT_INPUT_ADJUST_NOTHING`, otherwise it jumps when the
  keyboard opens and the drag no longer matches `params.y`. The app window needs the same:
  pulling the notification shade down changed the insets and visibly stretched the window.
- The Transsion power saver force-stops apps from inside system_server even when they are
  foreground (`dumpsys activity exit-info <pkg>`: FORCE STOP, importance 100). Two victims: the
  app in a virtual display (the window is left showing the display's home task, i.e. the
  launcher) and the top app of the default display (the game being played next to a window
  simply disappears). `HookSystem` skips that `forceStopPackage` call for a package that has a
  window or is the visible top activity of display 0; the log line is
  `forceStop blocked for <pkg> (window|foreground)`.
- A force stop the user asks for from Settings is still allowed: Settings is the top activity
  at that moment, so the target app is neither on screen nor in a window.
- `countTasksOnDisplay` classifies tasks by activity type, never by the home package name:
  this phone has two home apps, so `resolveActivity(CATEGORY_HOME)` answers with the resolver
  and the launcher counted as a live app task, which kept a dead window open as a floating
  launcher.
- Clamping must use the cached `Display.getSize()`, never `resources.displayMetrics`: the app's
  resources lag behind a rotation and report the app area, so a window placed for the old
  orientation stayed half off the new one until a drag clamped it.
- The keyboard only appears inside a window when the virtual display's IME policy is LOCAL
  (`showImeInWindow`). The "Show keyboard" menu item flips the policy for that window and calls
  InputMethodManagerService in-process (`showCurrentInputLocked`) with the display's focused
  window token, because the binder path would fail its uid check.
- Double tap on the expanded title bar closes the window. A tap that changes state (expand a
  collapsed icon, leave Small, restore from mini) resets the double-tap timer so a quick second
  tap cannot close what the first tap just restored.
- The collapsed icon lives on a screen side (never the middle): it snaps to the nearest side on
  release, remembers that side plus a vertical offset, and `rotate()` re-places it on the same
  side instead of running the window placement logic. Its clamp uses `Display.getSize()`, the
  app area, so it cannot sit under the cutout or the navigation bar.
- A View/Compose alpha does not reach the `SurfaceView`'s own layer, so the collapse crossfade
  cannot fade the app content by itself. Collapse mirrors the expand: `isCollapsed = true` starts
  the crossfade at the card's real size, the app surface is faded through
  `SurfaceControl.Transaction.setAlpha`, and `updateWindowLayoutSize()` / `placeCollapsedIcon()`
  run only after the crossfade (200ms), never in the same frame. Doing it in the same frame
  played the fade inside 46dp and made the whole card jump to the edge; sliding the window there
  made the card lurch. Do not animate the window rect during the collapse. Minimize/restore fade
  `params.alpha`, which the surface layer inherits.
- The collapsed icon branch must fill the Crossfade's box and centre its content (`fillMaxSize`
  + `Alignment.Center`), and the collapsed window must be exactly `collapsedIconPx`, not
  WRAP_CONTENT. The Crossfade lays its children out top-start: an uncentred icon sat at the
  card's corner while the card was still composed, then jumped to the centre when the card was
  disposed — the "teleport to the side" the owner kept seeing.
- A rotation is one hard cut, never a tween. `AppWindow.rotate()` sets `rotationSettling`, which
  makes the Compose size animation snap and ignores surface-driven VirtualDisplay resizes until
  the settle job (300ms) lifts it; the clamp then runs against the *target* size, not the view
  that still holds the old orientation. Tweening it made the window pass through "old width +
  new height" frames and resized the virtual display on every one of them: a 90-degree flip
  showed a fat, half-off window for seconds on the test phone.
- This ROM keeps no logcat lines for the app uid (`logcat -d --uid <app>` is empty). The window
  process mirrors its rotation lines through `IYAMFManager.logLine` into `/data/system/reYAMF.log`
  (`I/reYAMF_Window`), because `android.util.Log` from the app never reaches any buffer.
- `compileSdk = 37` needs the platform installed in CI (`sdkmanager
  "platforms;android-37"`).
- Signing key lives in GitHub secrets (`KEYSTORE_B64`, `KEYSTORE_PASSWORD`);
  a local copy is in `/home/admin/yamf/keystore/` on the VPS. Never commit it.

## Boundaries

- `xposed/hook/*` and `xposed/compat/*` are upstream plumbing. Change only when a
  slice needs it, and state why.
- `manager/core/*` (Room, Hilt modules) is upstream. Prefer adding a use case over
  editing the data layer.
- Do not change `applicationId` without a full grep for `com.mja.reyamf` (the
  package name appears in `ActivityStarterHook.kt:217` and the manifest).
