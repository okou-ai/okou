# Okou mobile design

Use this specification when designing, implementing, and reviewing Okou Android
and iOS product UI and user-facing behavior. The specification is organized
into four areas:

1. **[Design principles](principles.md)** — Shared brand visual identity and
   five core mobile design principles governing trade-offs across Android and
   iOS.
2. **Shared design specifications (`shared/`)** — Cross-surface foundations,
   layout, components, motion, and state/feedback rules defined once and reused
   everywhere.
3. **Feature specifications (`features/`)** — Surface-specific user flows,
   states, shipped English copy, feature-specific icons, and deliberate
   exceptions linked back to `shared/`, with brief platform callouts only where
   Android and iOS intentionally differ.
4. **Platform-only specifications (`platform/android/`, `platform/ios/`)** —
   Capabilities that exist natively on only one platform (such as Android App
   Shortcuts, Quick Settings Tiles, home-screen widgets, and self-update panels,
   or iOS Liquid Glass and scroll-edge blur).

For engineering architecture, design-system code mapping, token/icon sync
pipelines, local storage, state ownership, security boundaries, and testing
conventions, see:

- **Android:** [Android engineering guides](../../docs/docs.md#android) and the
  [Android Design System](../../docs/android/android-design-system.md).
- **iOS:** [iOS engineering guides](../../docs/docs.md#ios) and the
  [Mobile Design System](../../docs/ios/mobile-design-system.md).

## Specification index

Chapters marked **Pending unification** currently live in `android/design/`
and remain authoritative for Android until unified across Android and iOS in
`mobile/design/`. Each chapter exists in one tree only.

### 1. Design principles

| Chapter                            | Status  | Scope                                                                                      |
| ---------------------------------- | ------- | ------------------------------------------------------------------------------------------ |
| [Design principles](principles.md) | Unified | Brand visual identity and five core principles governing hierarchy, parity, context, and states |

### 2. Shared design specifications

| Chapter                                                                       | Status              | Scope                                                                                      |
| ----------------------------------------------------------------------------- | ------------------- | ------------------------------------------------------------------------------------------ |
| [Foundations](shared/foundations.md)                                          | Unified             | Value sources, typography, spacing, accessibility, color roles & exceptions, core icons    |
| [Layout and navigation](../../android/design/shared/layout-and-navigation.md) | Pending unification | Panes, insets, app bars, full-screen entry screens, external/in-app links, Back, stability |
| [Components](../../android/design/shared/components.md)                       | Pending unification | Platform component selections and Okou overrides for lists, search, forms, and panels      |
| [Motion](shared/motion.md)                                                    | Unified             | Timing curves, page slide-over, predictive Back, in-place transitions, and reduced motion  |
| [State and feedback](shared/state-and-feedback.md)                            | Unified             | Data patterns, caches, retries, loading/empty/error states, saving, feedback, and copy     |

### 3. Feature specifications

| Chapter                                                                       | Status              | Scope                                                                                     |
| ----------------------------------------------------------------------------- | ------------------- | ----------------------------------------------------------------------------------------- |
| [Workspace](../../android/design/features/workspace.md)                       | Pending unification | Sign-in, cold start, workspace selection/switching, sensitive actions, and sign-out       |
| [Inbox](../../android/design/features/inbox.md)                               | Pending unification | Header, bottom bar, filters, chat & Project rows, working spinner, gestures, Undo         |
| [Workspace search](../../android/design/features/workspace-search.md)         | Pending unification | Unified omnibox hub, Home-to-Search transition, blank search, and results                 |
| [For You](../../android/design/features/for-you.md)                           | Pending unification | Inbox entry, unread dot, card deck and dock, custom directions, dismissal, reminders      |
| [Conversation](../../android/design/features/conversation.md)                 | Pending unification | Transcript, app bar, triggers, reading/auto-read, runs, recovery, Find, Resources, rules  |
| [Conversation content](../../android/design/features/conversation-content.md) | Pending unification | Markdown/GFM, inline HTML, math, tables, inline media, code, diagrams, HTML preview       |
| [Conversation cards](../../android/design/features/conversation-cards.md)     | Pending unification | Trusted links, resource & action cards, Browser, Device, Connector, Banking, MCP, Options |
| [Mail review](../../android/design/features/mail-review.md)                   | Pending unification | Single-draft and batch mail review, bounce breakdown, selection, and bulk actions         |
| [Composer](../../android/design/features/composer.md)                         | Pending unification | Input layout, short windows, voice input, quotes, drafts, attachments, send & queue       |
| [Workflows](../../android/design/features/workflows.md)                       | Pending unification | Workflow catalog, detail, editor, automations, and schedule editor                        |
| [Connectors](../../android/design/features/connectors.md)                     | Pending unification | Connector catalog, service detail, accounts, access policy, firewall, authorization       |
| [Custom connectors](../../android/design/features/custom-connectors.md)       | Pending unification | Custom HTTP and MCP connector creation, editing, sharing, deletion, and presentation      |
| [Computers](../../android/design/features/computers.md)                       | Pending unification | Okou Cloud Computers concurrency, device catalog, setup, presence, access, and sharing    |
| [Remote sessions](../../android/design/features/remote-sessions.md)           | Pending unification | Full-window remote desktop, desktop tools, remote terminal, and session recovery          |
| [Artifacts](../../android/design/features/artifacts.md)                       | Pending unification | Artifact catalog, preview framing, continuous browsing, unified Find, and quoting         |
| [Document viewers](../../android/design/features/document-viewers.md)         | Pending unification | Markdown, text/code/JSON, structure views, tabular CSV/TSV & SQLite, diffs, archives      |
| [Media viewers](../../android/design/features/media-viewers.md)               | Pending unification | Image viewer & details, video/audio playback, PDF viewer, and hosted presentations        |
| [Sharing](../../android/design/features/sharing.md)                           | Pending unification | Shared link-visibility contract, conversation snapshots, artifact export & access         |
| [Settings](../../android/design/features/settings.md)                         | Pending unification | Overview, preferences & sync, Personal instructions, time zone, tools, licenses           |
| [Models](../../android/design/features/models.md)                             | Pending unification | Model picker, subscriptions & limits, and subscription token usage                        |
| [Credits](../../android/design/features/credits.md)                           | Pending unification | Read-only credit balance, member balances, and credit usage                               |
| [Notifications](../../android/design/features/notifications.md)               | Pending unification | Notification setting, permission timing, tray appearance, tap routing, and sync           |
| [Developer options](../../android/design/features/developer-options.md)       | Pending unification | Build commit, feature switches, run debug logs, push diagnostics and recent push records  |
| [Home screen](../../android/design/features/home-screen.md)                   | Pending unification | Quick-entry routing, App Shortcuts, Quick Settings Tiles, and home-screen widgets         |
| [App updates](../../android/design/features/app-updates.md)                   | Pending unification | Check timing, Settings indicator and entry, downloads, and required updates               |

## What belongs in `mobile/design/`

Keep this directory strictly focused on **user-observable mobile product design
and interaction contracts** that guide designers, engineers, and reviewers
across Android and iOS.

| Belongs in `mobile/design/`                                                    | Belongs elsewhere                                                                                         | Authoritative home                                                                                                                           |
| ------------------------------------------------------------------------------ | --------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------- |
| Durable brand and mobile UX principles                                         | Engineering architecture, state-graph ownership, module layering, and concurrency rules                   | [`docs/android/`](../../docs/docs.md#android) and [`docs/ios/`](../../docs/docs.md#ios)                                                      |
| Visual foundations, platform component choices, and deliberate Okou overrides  | Token/Lucide generation scripts, Compose/SwiftUI package layout, code mapping, and Debug Catalogs         | [`docs/android/android-design-system.md`](../../docs/android/android-design-system.md) and [`docs/ios/mobile-design-system.md`](../../docs/ios/mobile-design-system.md) |
| Visual foundations, platform component choices, and deliberate Okou overrides  | Verbatim recitations of unmodified Material 3 or Apple HIG default dimensions, alphas, or internal tokens | Platform UI libraries and source                                                                                                             |
| User-facing flows, layout rules, copy, states, recovery, and accessibility     | HTTP endpoints, URL schemes, internal feature-switch keys, raw API JSON field names, and host regexes     | API contracts, server schemas, and source code                                                                                               |
| Semantic component roles and product-level motion/timing intent                | App-private Kotlin/Compose or Swift/UIKit class, view, style, composable, modifier, drawable, or SDK names | Self-explanatory source and the Android / iOS design-system guides                                                                           |
| Disposable-cache user effects (e.g., offline reuse, revocation clearing)       | Low-level storage paths, byte/LRU caps, parser internals, and third-party media/PDF/WebView APIs          | [`docs/android/android-local-storage.md`](../../docs/android/android-local-storage.md), [`docs/ios/ios-development.md`](../../docs/ios/ios-development.md), and source |
| High-level behavioral verification criteria for key flows                      | PR-level regression test scripts, synthetic screenshot recipes, and trigonometric/frame-race math         | Automated tests, [`docs/android/android-testing.md`](../../docs/android/android-testing.md), and [`docs/ios/ios-testing.md`](../../docs/ios/ios-testing.md) |
| Current shipped product design (or active design in the same PR)               | Unimplemented future research, phased rollout roadmaps, historical baseline versions, and task changelogs | Git history or the owning GitHub issue/PR                                                                                                    |

## Maintaining the specification

Both Android and iOS implementations follow this specification. Before adding
mobile product UI or changing its specified behavior or presentation, update
the relevant chapter and its verification criteria, then implement and verify
against the spec. Design and implementation may share one PR.

### Authoring rules

- **Write in English** and use the exact shipped English copy for user-facing
  labels, buttons, empty states, and error messages across Android and iOS.
- **Place every rule in one layer only:**
  - Put cross-app brand identity and UX trade-offs in [principles.md](principles.md).
  - Put reusable geometry, typography, color exceptions, motion, retries,
    feedback, and copy patterns once in `shared/`. Register every deliberate
    color, typography, or touch-target override in
    [Foundations](shared/foundations.md).
  - Put surface-specific flows, state transitions, copy, feature-specific
    icons, and feature-scoped exceptions in `features/`, linking to `shared/`
    instead of repeating shared spacing, touch targets, 200% font scaling /
    Dynamic Type, reduced motion, or retry rules. Do not duplicate exhaustive
    feature lists inside `shared/`.
  - Keep Android-only or iOS-only capabilities in `platform/android/` or
    `platform/ios/` (or in brief `### Android` / `### iOS` callouts inside a
    shared feature chapter when the divergence is small). Always order platform
    callouts and comparisons as **Android first, then iOS**.
  - Never keep two copies of the same chapter across `mobile/design/` and
    `android/design/`.
- **Describe behavior, not plumbing:**
  - Name standard platform components where they define the design (such as
    Material 3 `TopAppBar`, `ListItem`, `FilterChip`, `OutlinedTextField`,
    `ModalBottomSheet` on Android, or system sheets, menus, and Liquid Glass
    materials on iOS), semantic theme roles (`SurfaceContainerLow`, `Primary`,
    `OnSurfaceVariant`, `Error`), and Lucide glyph names (such as
    `list-filter`, `ellipsis-vertical`).
  - Use plain semantic names for app composites (such as _shared adaptive
    panel_, _shared confirmation dialog_, _shared action menu_, _shared
    composer_) instead of Android or iOS app-private class, view, style, or
    function names. Treat Android and iOS as peer clients sharing one product
    contract rather than framing either as a subordinate copy.
  - Describe server capabilities and workspace gates in user terms ("when model
    usage is enabled for the workspace", "when the account has no visible name
    or email") rather than HTTP routes, feature-switch keys, or JSON fields.
- **Record overrides, not defaults:** Specify the native platform component and
  variant, then document only deliberate Okou values or overrides with their
  affected state, role or measurement, and scope.
- **Keep verification concise:** End feature chapters with a short
  `## Verification` list covering the key user-observable states and edge cases
  (narrow/short windows, 200% font / large Dynamic Type, light/dark, RTL,
  reduced motion, failure recovery) without embedding test instructions inside
  normative prose or appending per-PR regression checklists.
- **Keep files focused and current:** Split a chapter when it accumulates
  independent domains, remove retired or unimplemented behavior in the same PR
  that changes the product, and rely on Git history for revision records.
