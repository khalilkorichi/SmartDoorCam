---
description: Enforce Global RTL Skeleton Screen & Shimmer across all Android and Windows UI screens, dialogs, modals, cards, and busy buttons.
trigger: always_on
---

# Global RTL Skeleton Screen & Shimmer Rule

Always apply the unified Right-to-Left (RTL) Skeleton & Shimmer system for every existing and future screen, page, card, thumbnail, modal, dialog, and async button in both `android-app` and `rust-app/ui`:

1. **Android (`SkeletonSystem.kt`)**:
   - Wrap root content in `ShimmerClockHost` so all skeletons share one lazy 60fps clock (0% CPU when idle).
   - Use `Modifier.rtlShimmer(...)`, `SkeletonBox`, `SkeletonCircle`, `SkeletonTextLine`, `SkeletonPill`, `SkeletonContainer`, and `SkeletonTransition` for loading content.
   - Use `Modifier.rtlButtonShimmer(busy)` on every async action button (including dialog confirm buttons, door controls, save/export/delete actions, and batch banners).
   - Keep standby, skeleton (`!runtimeReady`), setup, and live HUD layers strictly mutually exclusive so icons never overlap.
2. **Windows (`rust-app/ui/index.html`)**:
   - Use `@keyframes sdcRtlShimmer` (strictly Right -> Left), `.sdc-skel`, `.sdc-skel-circle`, `.sdc-skel-line`, `.sdc-skel-pill`, `.sdc-skel-dark`, and `.sdc-skel-btn-busy` with automatic `:root` / `html.dark` and `prefers-reduced-motion` support.
   - Mirror real card/grid/form/modal geometry and apply `.sdc-skel-btn-busy` to async buttons.
3. **Never regress**: Preserve RTL from Frame 0, Stale-While-Revalidate (no skeleton flicker on background polling), Reduced Motion static fallback, TalkBack/ARIA polite labels, and untouched WebRTC/MQTT camera protocol logic.
