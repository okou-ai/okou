# Mobile design principles

These principles govern Okou mobile product design decisions, exception reviews,
and trade-offs across Android and iOS, spanning all shared, feature, and
platform-specific specifications.

## Brand and visual identity

Okou is warm, clear, and capable across Web, Android, and iOS. Preserve the
shared Amber/Ink action pair, Geist and Geist Mono typography, Lucide icons
with native optical weight, the Okou wordmark, and the default assistant
artwork. Quiet neutral surfaces let work and agent identity lead. Reserve filled
actions for primary commitments. Android uses a readable workspace accent for
text buttons and interactive states. Use a bottom composer, predictable
navigation, grouped tool entries, and an immediately available send/stop action.

## Core principles

1. **Prioritize the common path and keep edge cases simple.**
   Optimize visual hierarchy, spacing, and control reachability for frequent
   tasks at default window and font sizes. In narrow or short windows, split
   screen, or large Dynamic Type / font sizes, allow layouts to reflow so
   content stays readable, controls stay reachable, and tasks remain
   completable. Start with the simplest standard behavior for uncommon cases;
   add custom handling only when clear user benefit justifies the complexity,
   and revisit the core flow if exceptions begin complicating it. Always
   protect user data, permissions, and accessibility.

2. **Unify product design and copy across mobile; implement platform-native
   capabilities on their owning platform.**
   Reuse the same components, copy, geometry, and motion for the same
   purpose—define each shared rule once in `shared/` and document the reason
   and scope of any deliberate exception. Android and iOS share one Okou
   product design, information architecture, page hierarchy, visual tokens (Web
   semantic colors, Geist and Geist Mono type, Lucide icons), signature
   surfaces (composer, bubbles and Markdown, model and mode chips, floating
   controls, inset grouped rows, chat rows, empty states, banners, cards,
   avatars, and logo tiles), and shipped English/localized copy without
   treating either client as a copy of the other. Platform-only capabilities
   belong strictly on the platform that natively provides them:
   - **Android:** Material 3 system chrome themed with Okou tokens (switches,
     checkboxes, radio buttons, sliders, bottom sheets with drag handles,
     dialogs, Snackbars, menus, pickers, tabs, top app bars, `arrow-left` Back
     with predictive Back, `⋮` overflow, and dropdown menus), opaque,
     borderless, flat tonal surfaces with no blur or control shadows (only
     floating layers—menus, sheets, and dialogs—take elevation), two-pane
     layouts, App Shortcuts, home-screen widgets, and TalkBack mechanics.
   - **iOS:** native Liquid Glass, `.soft` scroll-edge blur, Apple HIG system
     chrome, system gestures, haptics, and VoiceOver/Dynamic Type mechanics.
   Start with each platform's native APIs and official libraries for
   navigation, gestures, keyboard/IME behavior, haptics, and accessibility.

3. **Preserve the user's context.**
   Retain usable content, reading position, drafts, selection, and keyboard
   focus across loading, refresh, resize, and back navigation. Keep gesture
   motion continuous within the viewport and honor reduced motion.

4. **Make state, feedback, and recovery explicit and safe.**
   Define when feedback appears, when writes take effect, and what the UI
   preserves while pending or on failure per
   [State and feedback](shared/state-and-feedback.md), and
   document feature-specific exceptions explicitly. Run safe retries in the
   background. Explain required waits, observed outcomes, and next actions near
   their origin without guessing causes or hypothetical risks. Clearly state
   the object, scope, and impact before deletion, authorization, or public
   sharing, and offer Undo where reversal is safe.

5. **Keep one authoritative product contract across Android, iOS, and Web.**
   Treat confirmed server state as authoritative and preserve identical
   business semantics across clients. Derive visible entries, enabled choices,
   and displayed content from current permissions, capabilities, and confirmed
   data.
