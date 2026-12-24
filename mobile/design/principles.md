# Mobile design principles

These principles govern Okou mobile product design decisions, exception reviews,
and trade-offs across iOS and Android, spanning all shared, feature, and
platform-specific specifications.

## Brand and visual identity

Okou is warm, clear, and capable across Web, iOS, and Android. Preserve the
shared Amber/Ink action pair, Geist and Geist Mono typography, Lucide icons
with native optical weight, the Okou wordmark, and the default assistant
artwork. Quiet neutral surfaces let work and agent identity lead; amber
identifies a primary commitment rather than decorating every control. Do not
substitute a competitor's primary palette, typeface, illustrations, or brand
motion.

Interaction conventions are references, not visual templates. Use a bottom
composer and predictable navigation; group related tools behind one entry and
keep the send/stop action immediately available. These conventions are informed
by [ChatGPT's conversation flow](https://mobbin.com/flows/8fb44197-0185-4f58-8f73-9ac86fc3d378),
[Claude's model and tool flows](https://mobbin.com/apps/claude-ios-d4f0ada4-3325-4c8e-9c3e-1115dbd469c9/754cdd57-a1c5-4553-b8fa-1c3c4eba8b2e/flows),
[Manus's task flows](https://mobbin.com/apps/manus-ios-5a1953a4-1dcd-4a22-a486-612735a15ef7/5aff77ed-6c06-428d-baf7-0e2c303374ca/flows),
[Perplexity's search and chat flows](https://mobbin.com/apps/perplexity-ios-87417f94-f7ac-487f-a94e-8e4472612f1e/8b7c170f-2328-5cfc-b048-ee0c4b8b6171/flows),
and [Apple's material guidance](https://developer.apple.com/design/human-interface-guidelines/materials).
External screenshots do not establish exact dimensions or opacity values.

## Eight durable principles

1. **Optimize common tasks first.**
   Make frequent actions easy to find and complete. Judge visual hierarchy,
   spacing, and balance at default window and font sizes. In narrow or short
   windows, split screen, or at large Dynamic Type / font sizes, allow layouts
   to reflow even if visual balance loosens—as long as content stays readable,
   controls stay reachable, and the task remains completable. Revisit the core
   flow when exceptions start complicating the common path.

2. **Keep exceptional cases simple.**
   Start with the simplest behavior that meets the user's need. Reuse standard
   interactions, platform behavior, and existing recovery paths. Accept minor
   limitations in uncommon cases when the task stays usable and safe. Add
   special handling only when clear user benefit justifies the complexity.
   Always protect user data, permissions, accessibility, and irreversible
   actions.

3. **Keep similar interactions consistent.**
   Reuse components, copy, geometry, and motion for the same purpose. Define
   every shared rule once in `shared/` and document the reason and scope of any
   deliberate exception.

4. **Keep mobile design and copy consistent; implement platform-native
   capabilities on their owning platform.**
   iOS and Android share the same Okou product design, information architecture,
   page hierarchy, visual tokens (Web semantic colors, Geist and Geist Mono
   type, Lucide icons), signature surfaces, and shipped English/localized
   copy—without treating either platform as a copy of the other.
   Okou's signature surfaces (composer, bubbles and Markdown, model and mode
   chips, floating controls, inset grouped rows, chat rows, empty states,
   banners, cards, avatars, and logo tiles) share the unified Okou mobile look
   across platforms.
   Platform-specific capabilities belong only on the platform that natively
   provides them:
   - **iOS:** native Liquid Glass, `.soft` scroll-edge blur, Apple HIG system
     chrome, system gestures, haptics, and VoiceOver/Dynamic Type mechanics.
   - **Android:** Material 3 system chrome themed with Okou tokens (switches,
     checkboxes, radio buttons, sliders, bottom sheets with drag handles,
     dialogs, Snackbars, menus, pickers, tabs, top app bars, `arrow-left` Back
     with predictive Back, `⋮` overflow, and dropdown menus), opaque,
     borderless, flat tonal surfaces with no blur or control shadows (only
     floating layers—menus, sheets, and dialogs—take elevation), two-pane
     layouts, App Shortcuts, home-screen widgets, and TalkBack mechanics.
   Start with each platform's native APIs and official libraries for navigation,
   gestures, keyboard/IME behavior, haptics, and accessibility.

5. **Preserve the user's context.**
   Retain usable content, reading position, drafts, selection, and keyboard
   focus across loading, refresh, resize, and back navigation. Keep gesture
   motion continuous within the viewport and honor reduced motion.

6. **Choose a data pattern for each operation.**
   Explicitly specify when feedback appears, when results take effect, and what
   the UI preserves while pending or on failure. Follow the shared data and
   write rules in [State and feedback](../../android/design/shared/state-and-feedback.md)
   and document feature-specific exceptions explicitly.

7. **Recover automatically where safe.**
   Keep safe retries in the background. Explain required waits, outcomes, or
   next actions near their origin. Describe observed effects and omit guesses
   about causes or hypothetical risks. Clearly state the object, scope, and
   impact before deletion, authorization, or public sharing, and offer Undo
   where reversal is safe.

8. **Share the product contract across iOS, Android, and Web.**
   Treat confirmed server state as authoritative and preserve identical
   business semantics across clients. Derive visible entries, enabled choices,
   and displayed content from current permissions, capabilities, and confirmed
   data.
