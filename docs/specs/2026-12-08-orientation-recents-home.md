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
- The virtual display's home stays `com.android.launcher3`; replacing it with an activity of
  the window process is reverted (it made the process resources follow the VD and the window
  shrank to zero, which crashed system_server).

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
- A window's display home stays `com.android.launcher3`; `DisplayHomeActivity` is removed.
- `resizeVirtualDisplay` rejects a non-positive size on the system_server side, so a bad frame
  from the window process can no longer kill the phone.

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
- The secondary home launch is left to the system (`com.android.launcher3`).
- Recents card for a task that is no longer in a session: untouched.
- Rotate while collapsed: not reachable (the menu is on the expanded title bar).
- Rotate while Small: leave Small first, then swap, like `rotate()` does.
- Locked window and phone rotation: refresh the screen size and re-place a collapsed icon;
  never swap the stored size and never re-layout.

## Risks
- Hosting an activity of the window process on the VD reconfigures that process' resources to
  the VD; this is why the home replacement is gone.
- A non-positive VirtualDisplay size kills system_server; the guard in `resizeVirtualDisplay`
  and the check in `applyVirtualDisplaySize` are both required.
- The recents hook returns `START_ABORTED` for a task that belongs to a YAMF display;
  any other task passes through untouched.

## Verify
- CI: `./gradlew testDebugUnitTest assembleRelease` green, APK stamp bumped.
- Device: open a landscape game from portrait; open the menu and Rotate; open the
  app from recents while it is collapsed; check `/data/system/reYAMF.log` for
  `recents:` and `home:` lines and `dumpsys activity activities` for launcher3.
