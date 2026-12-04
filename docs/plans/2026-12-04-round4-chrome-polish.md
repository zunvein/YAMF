# Round 4 — chrome polish (owner's daily-drive list)

Status: implementing in one build (owner tests once; every push costs a soft reboot).

## Owner's requests

1. **Hide app title.** A toggle that drops the label from the title bar, leaving only the
   app icon, centred.
2. **Drag feedback + drag that follows the finger.** While dragging the title bar, show a
   visual hint when releasing would turn the window Small. Dragging the window to the
   middle of the left/right edge must *place* it there, not shrink it.
3. **Pin on top.** With two windows open, pin one so it stays above the other while the
   other one is being used.
4. **Edge pill look + dock anchor.** Pill thickness and gap from the screen edge (flush at
   0), and a vertical offset for the dock panel that opens from the pill.
5. **IME glitch.** With the keyboard open, the edge pill jumps up / moves oddly.
6. **Collapsed icon bug.** Dragging the collapsed icon into a corner makes the window open
   in Small. Corner snap must only apply to the expanded window.

## Root causes

- **(2) and (6)** `AppWindow.droppedOnCorner()` required `|params.x| >= maxX - 48dp` and
  `|params.y| >= maxY - 48dp`. `maxX/maxY` are the clamp ranges of the window; for a window
  as wide/tall as the screen they are smaller than the 48dp margin, so the test is always
  true and *any* drag that reaches an edge arms the corner snap. It also ran for the
  collapsed icon (`isDraggingBar` is shared). The corner is now decided by the **finger**
  position inside a 72dp square at each screen corner, only for the expanded window.
- **(3)** Every window is its own `TYPE_APPLICATION_OVERLAY`; z-order is add order, and a
  window raises itself by `removeViewImmediate` + `addView`. A pinned window is re-raised
  after any other window raises itself, so it stays on top.
- **(5)** The pill overlay had no `FLAG_LAYOUT_NO_LIMITS` and no `fitInsetsTypes = 0`, so
  WindowManager re-fitted it (moved it up) when the IME opened. The pill now ignores all
  fit insets and asks for `SOFT_INPUT_ADJUST_NOTHING`.

## Acceptance criteria

- Title bar shows icon + label, or icon only when "Hide app title" is on; the icon stays
  centred and the back/menu buttons still work.
- Dragging the expanded window to the middle of an edge leaves it there. Dragging it into a
  screen corner shows the "Small" hint and releasing shrinks it flush in that corner.
- Dragging the collapsed icon anywhere never changes the size.
- Pinning window A, then tapping window B, keeps A above B. Unpin restores normal raising.
- Pill thickness/gap sliders change the pill immediately after the sidebar restarts; 0 gap
  is flush with the edge. Dock offset moves the panel down/up and never off screen.
- With the IME open, the pill stays where it was and still follows the finger.

## Non-goals

- No new dependencies, no schema change, no AIDL change.
- No redesign of the sidebar panel; only its vertical anchor is configurable.
- Corner snap stays a drag gesture; no new button for Small.

## Touched

- `common/model/Config.kt` — 4 new fields, each guarded for old JSON.
- `manager/window/WindowGeometry.kt` (new) — pure corner/pill/dock math.
- `manager/window/AppWindow.kt` — corner zone, snap preview state, collapsed guard, pin.
- `manager/window/WindowService.kt` — pinned-window registry + raise.
- `manager/ui/window/AppWindowScreen.kt` — title toggle, snap hint, pin menu + border.
- `manager/sidebar/SidebarService.kt` — pill thickness/margin, no fit insets.
- `manager/sidebar/SidebarMenuService.kt` — dock anchor offset.
- `manager/ui/main/MainScreen.kt`, `MainViewModel.kt` — pill + dock controls.
- `manager/ui/setting/SettingScreen.kt`, `SettingViewModel.kt` — hide-title switch.
- `res/values/strings.xml`, `res/drawable/ic_pin.xml`.

## Verify

- CI: `gh run list --repo zunvein/YAMF --limit 1 --workflow build.yml` → success.
- Pure math cross-checked on the VPS against the old failing cases (see the run in the
  commit message / session log): edge-middle drag must not arm, corners must arm, the
  collapsed path never arms.
- Device: owner's single test round.
