# Window orientation, recents restore, display home

## Problem
1. A game that only runs landscape is launched onto a portrait-shaped VirtualDisplay
   (the window uses the portrait defaults), so the app is rotated or letterboxed and
   looks broken.
2. The system recents shows the floating app's task. Tapping that card calls
   `startActivityFromRecents`, which moves the task to display 0: the app opens
   fullscreen, the window is left showing the display's home, and the collapsed icon
   now points at that home.
3. Every VirtualDisplay gets a system home task. On this phone the resolver picks
   `com.android.launcher3` (the OEM launcher does not register for secondary
   displays), so a full launcher process runs for every floating window.

## Outcome
- A fixed-landscape app opens in a landscape-shaped window, even on a portrait phone.
- The window menu has **Rotate**: it swaps the window's shape and pins it, so a later
  phone rotation does not undo it.
- Tapping the floating app's card in recents brings the floating window forward
  (expands a collapsed icon, reveals a minimized window) instead of going fullscreen.
- The virtual display's home is a YAMF activity (empty, black), not launcher3.

## Acceptance criteria
- Opening a `screenOrientation=landscape|sensorLandscape|reverseLandscape|userLandscape`
  app on a portrait phone creates a window whose content is wider than tall.
- The same app opened on a landscape phone still gets a landscape window.
- A fixed-portrait app on a landscape phone gets a taller-than-wide window.
- The Rotate menu item flips a portrait window to landscape (and back) and the phone
  rotating afterwards does not change the window's shape.
- Tapping the recents card of a window's task does not move the task to display 0;
  the window comes to the front instead. The log line is
  `recents: task=N is the window on display=D, restoring the window`.
- A window's display home is `com.mja.reyamf/.manager.window.DisplayHomeActivity`;
  `dumpsys activity activities` no longer shows a launcher3 task on that display.
- If the home relaunch fails, the original launcher3 launch still runs (fallback).

## Non-goals
- Overriding the app's own `screenOrientation` (we shape the display; the app still
  decides what it renders).
- Changing the phone's default launcher or disabling `com.android.launcher3` globally.
- Remembering the orientation per package across windows.
- Reworking the existing per-orientation size memory (portrait/landscape slots stay).

## Data
- New bundle key `orientationLock`: 0 = auto, 1 = landscape, 2 = portrait.
- No Room schema change. No config field change.

## Edge cases
- Home launch without a display id, or for a display that is not a YAMF session:
  leave the launch untouched (launcher3 stays).
- Recents card for a task that is no longer in a session: untouched.
- Rotate while collapsed: not reachable (the menu is on the expanded title bar).
- Rotate while Small: leave Small first, then swap, like `rotate()` does.
- Locked window and phone rotation: re-clamp and re-place, never swap the stored size.

## Risks
- A wrong display id in the home hook could start our activity on the phone display;
  guarded by `displayId != DEFAULT_DISPLAY` and `sessions.containsKey(displayId)`.
- The home relaunch aborts the system launch only after the replacement started.
- The recents hook returns `START_ABORTED` for a task that belongs to a YAMF display;
  any other task passes through untouched.

## Verify
- CI: `./gradlew testDebugUnitTest assembleRelease` green, APK stamp bumped.
- Device: open a landscape game from portrait; open the menu and Rotate; open the
  app from recents while it is collapsed; check `/data/system/reYAMF.log` for
  `recents:` and `home:` lines and `dumpsys activity activities` for launcher3.
