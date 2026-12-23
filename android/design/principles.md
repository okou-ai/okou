# Design principles

These eight principles govern Android design decisions, exception reviews, and
trade-offs across all shared and feature specifications.

1. **Optimize common tasks first.**
   Make frequent actions easy to find and complete. Judge visual hierarchy,
   spacing, and balance at default window and font sizes. In narrow or short
   windows, split screen, or at large font sizes, allow layouts to reflow even
   if visual balance loosens—as long as content stays readable, controls stay
   reachable, and the task remains completable. Revisit the core flow when
   exceptions start complicating the common path.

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

4. **Copy the iOS page, use Material for system chrome, brand the signature
   surfaces.**
   Page layout and hierarchy follow iOS for the features Android has, without
   adding features. System chrome and behavior are Material 3, themed with Okou
   colors, Geist type, shapes, and spacing: switches, checkboxes, radio buttons,
   sliders, bottom sheets with their drag handle, dialogs, Snackbars, menus,
   pickers, tabs, top app bars, `arrow-left` Back with predictive Back, the `⋮`
   overflow, and a dropdown menu where iOS shows a `⌃⌄` pop-up button. Okou's
   signature surfaces keep the branded iOS look even where Material has an
   equivalent: the composer, bubbles and Markdown, model and mode chips,
   floating top buttons, inset grouped rows, chat rows, empty states, banners,
   cards, avatars, and logo tiles. iOS glass becomes an opaque surface, with no
   blur. Buttons, chips, fields, the composer, and floating controls are flat;
   only menus, sheets, and dialogs float with elevation. Start with Android
   platform APIs and official libraries for behavior (gestures, Back, IME,
   haptics, accessibility). Record each visible difference from iOS as a
   platform exception.

5. **Preserve the user's context.**
   Retain usable content, reading position, drafts, selection, and keyboard
   focus across loading, refresh, resize, and Back. Keep gesture motion
   continuous within the viewport and honor reduced motion.

6. **Choose a data pattern for each operation.**
   Explicitly specify when feedback appears, when results take effect, and what
   the UI preserves while pending or on failure. Follow the shared data and
   write rules in [State and feedback](shared/state-and-feedback.md) and
   document feature-specific exceptions explicitly.

7. **Recover automatically where safe.**
   Keep safe retries in the background. Explain required waits, outcomes, or
   next actions near their origin. Describe observed effects and omit guesses
   about causes or hypothetical risks. Clearly state the object, scope, and impact
   before deletion, authorization, or public sharing, and offer Undo where
   reversal is safe.

8. **Share the product contract across Android, Web, and iOS.**
   Treat confirmed server state as authoritative and preserve identical
   business semantics across clients. Derive visible entries, enabled choices,
   and displayed content from current permissions, capabilities, and confirmed
   data.
