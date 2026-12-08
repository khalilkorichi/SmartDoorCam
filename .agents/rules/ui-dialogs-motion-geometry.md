---
trigger: always_on
---

# Permanent UI Standards: Dialog Buttons, Floating Prompt Motion & Concentric Dock Geometry

Apply these permanent standards across all existing and future screens, dialogs, floating docks, and panels in SmartDoorCam:

1. **Confirmation & Delete Dialogs (`SmartActionDialog` in `AppDialogs.kt`)**:
   - NEVER use raw Material 3 `AlertDialog` `confirmButton`/`dismissButton` slots for `Button` + `OutlinedButton` pairs (which collide with `0.dp` gap in RTL).
   - ALWAYS use `SmartActionDialog` with Frame-0 RTL (`View.LAYOUT_DIRECTION_RTL` + `LayoutDirection.Rtl`), equal-width (`weight(1f)`), equal-height (`44.dp`), `RoundedCornerShape(12.dp)` action buttons separated by explicit `Arrangement.spacedBy(12.dp)`, and built-in `.rtlButtonShimmer(busy)` on async confirm buttons.
2. **Floating Prompt Enter/Exit Slide Direction**:
   - Bottom-anchored overlays (`SessionExitFloatingBox`, `CameraRebootFloatingBox` when `!navOnTop`) MUST slide **from bottom to top (`+Y -> 0`)** on enter and **from resting place to bottom (`0 -> +Y`)** on exit.
   - Top-anchored overlays (`navOnTop == true`) MUST mirror cleanly (`-Y -> 0` enter, `0 -> -Y` exit).
3. **Concentric Floating Dock & Active Pill Spacing**:
   - Every nested active pill inside a rounded container MUST follow exact concentric corner math `innerRadius = outerRadius - insetPadding` (e.g., `FloatingNavDock`: `26.dp` outer radius, `8.dp` uniform outer/side inset padding, `18.dp` active pill radius) with clean separation from the drag handle so active pills never stick to container edges.
