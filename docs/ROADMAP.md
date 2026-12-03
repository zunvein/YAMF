# Roadmap

One slice per cycle, each one shippable as an APK.

## S0 — build baseline (done when CI is green)

- Fork to `zunvein/YAMF`, label `YAMF`.
- GitHub Actions builds a signed release APK and republishes the `nightly` release.
- No behaviour changes; this proves the toolchain and gives a reference APK.

## S1 — window chrome

- Slim title bar: back, icon + label, overflow.
- `injectKeyEvent(displayId, KEYCODE_BACK)` added to the manager proxy/service.
- Overflow opens an anchored menu (minimize / fullscreen / collapse / close).
- Delete `SuperMenuOverlay` and the two 20dp `leftBackGesture`/`rightBackGesture`
  strips.

## S2 — sidebar rewrite

- One service, one overlay window parked off-screen at `x = -panelWidth`.
- Drag from the edge follows the finger; release snaps open or closed.
- Icon grid of pinned apps, tap to float, long-press to remove.
- Non-touchable when closed.

## S3 — polish

- Pin from the app list (long-press) with feedback.
- Remove the `reduceDPI` footgun or clamp it.
- Fix double-tap-close on the bar, keyboard-ime edge cases.
- Strings: no leftover "reYAMF" text.

## S4 — release

- Tag `v1.0.0`, release APK, upgrade note (uninstall reYAMF first).
