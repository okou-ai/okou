# Okou Android design

Use this specification when designing, implementing, and reviewing Android product
UI and user-facing behavior. The specification is organized into three layers:

1. **[Design principles](principles.md)** — Durable product and Android design
   values that guide trade-offs across the app.
2. **Shared design specifications (`shared/`)** — Cross-surface foundations,
   layout, components, motion, and state/feedback rules defined once and reused
   everywhere.
3. **Feature specifications (`features/`)** — Surface-specific user flows, states,
   shipped English copy, and deliberate exceptions linked back to `shared/`.

For engineering architecture, local storage, Compose state ownership, manifest
security, and testing conventions, see the
[Android engineering guides](../../docs/docs.md#android).

## Specification index

### 1. Design principles

| Chapter                            | Scope                                                                            |
| ---------------------------------- | -------------------------------------------------------------------------------- |
| [Design principles](principles.md) | Eight durable principles governing hierarchy, native defaults, context, and sync |

### 2. Shared design specifications

| Chapter                                                  | Scope                                                                                     |
| -------------------------------------------------------- | ----------------------------------------------------------------------------------------- |
| [Foundations](shared/foundations.md)                     | Value sources, typography, spacing, accessibility, color roles & exceptions, and icons    |
| [Layout and navigation](shared/layout-and-navigation.md) | Panes, insets, app bars, full-screen entry screens, external links, Back, and stability   |
| [Components](shared/components.md)                       | Material 3 component selections and Okou overrides for lists, search, forms, and panels   |
| [Motion](shared/motion.md)                               | Timing curves, page slide-over, predictive Back, in-place transitions, and reduced motion |
| [State and feedback](shared/state-and-feedback.md)       | Data patterns, caches, retries, loading/empty/error states, saving, Snackbar, and copy    |

### 3. Feature specifications

| Chapter                                                    | Scope                                                                                            |
| ---------------------------------------------------------- | ------------------------------------------------------------------------------------------------ |
| [Workspace](features/workspace.md)                         | Sign-in, cold start, workspace selection/switching, sensitive actions, and sign-out              |
| [Inbox](features/inbox.md)                                 | Header, bottom bar, filters, chat & Project rows, working spinner, gestures, Undo                |
| [Workspace search](features/workspace-search.md)           | Unified omnibox hub, Home-to-Search transition, blank search, and results                        |
| [For You](features/for-you.md)                             | Inbox entry, unread dot, card deck and dock, custom directions, dismissal, reminders             |
| [Conversation](features/conversation.md)                   | Transcript, app bar, triggers, reading/auto-read, runs, recovery, Find, Resources                |
| [Conversation content](features/conversation-content.md)   | Markdown/GFM, inline HTML, math, tables, inline media, code, diagrams, HTML preview              |
| [Conversation cards](features/conversation-cards.md)       | Trusted links, resource & action cards, Browser, Device, Connector, Banking, MCP                 |
| [Mail review](features/mail-review.md)                     | Single-draft and batch mail review, bounce breakdown, selection, and bulk actions                |
| [Composer](features/composer.md)                           | Input layout, short windows, voice input, quotes, drafts, attachments, send & queue              |
| [Workflows](features/workflows.md)                         | Workflow catalog, detail, editor, automations, and schedule editor                               |
| [Connectors](features/connectors.md)                       | Connector catalog, service detail, accounts, access policy, firewall, authorization              |
| [Computers](features/computers.md)                         | Okou Cloud Computers concurrency, remote devices catalog, presence, access, sharing              |
| [Artifacts and viewers](features/artifacts-and-viewers.md) | Artifact catalog, continuous browsing, document/code/ZIP/image/media/PDF/deck views              |
| [Sharing](features/sharing.md)                             | Shared link-visibility contract, conversation snapshots, artifact export & access                |
| [Settings](features/settings.md)                           | Overview, preferences & sync, Personal instructions, time zone, tools, licenses                  |
| [Models and usage](features/models-and-usage.md)           | Model picker, subscriptions & limits, subscription token usage, credit balance, and credit usage |
| [Notifications](features/notifications.md)                 | Notification setting, permission timing, tray appearance, tap routing, and sync                  |
| [Developer options](features/developer-options.md)         | Debug-gated build commit, push diagnostics, recent push records, and feature switches            |
| [Home screen](features/home-screen.md)                     | Quick-entry routing, App Shortcuts, Quick Settings Tiles, and home-screen widgets                |
| [App updates](features/app-updates.md)                     | Check timing, toolbar & Settings entry, update detail, downloads, and forced update              |

## What belongs in `android/design/`

Keep this directory strictly focused on **user-observable product design and
interaction contracts** that guide designers, engineers, and reviewers.

| Belongs in `android/design/`                                                    | Belongs elsewhere                                                                                         | Authoritative home                                                                                |
| ------------------------------------------------------------------------------- | --------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------- |
| Durable product and Android UX principles                                       | Engineering architecture, state-graph ownership, module layering, and concurrency rules                   | [`docs/android/`](../../docs/docs.md#android)                                                     |
| Visual foundations, Material 3 component choices, and deliberate Okou overrides | Verbatim recitations of unmodified Material 3 library default dimensions, alphas, or internal tokens      | Material 3 library defaults and source                                                            |
| User-facing flows, layout rules, copy, states, recovery, and accessibility      | HTTP endpoints (`/api/...`), internal feature-switch keys, raw API JSON field names, and host regexes     | API contracts, server schemas, and source code                                                    |
| Semantic component roles and product-level motion/timing intent                 | App-private Kotlin/Compose class, composable, modifier, drawable-file, or Intent/Service symbol names     | Self-explanatory Kotlin source and comments                                                       |
| Disposable-cache user effects (e.g., offline reuse, revocation clearing)        | Low-level storage paths (`cacheDir`, `noBackupFilesDir`), byte/LRU caps, and third-party media/PDF APIs   | [`docs/android/android-local-storage.md`](../../docs/android/android-local-storage.md) and source |
| High-level behavioral verification criteria for key flows                       | PR-level regression test scripts, synthetic screenshot recipes, and trigonometric/frame-race math         | Automated tests and [`docs/android/android-testing.md`](../../docs/android/android-testing.md)    |
| Current shipped product design (or active design in the same PR)                | Unimplemented future research, phased rollout roadmaps, historical baseline versions, and task changelogs | Git history or the owning GitHub issue/PR                                                         |

## Maintaining the specification

The Android implementation follows this specification. Before adding product UI
or changing its specified behavior or presentation, update the relevant chapter
and its verification criteria, then implement and verify against the spec.
Design and implementation may share one PR.

### Authoring rules

- **Write in English** and use the exact shipped Android English copy for
  user-facing labels, buttons, empty states, and error messages.
- **Place every rule in one layer only:**
  - Put cross-app trade-offs in [principles.md](principles.md).
  - Put reusable geometry, typography, color exceptions, motion, retries,
    feedback, and copy patterns once in `shared/`. Register every deliberate
    color or typography override in [Foundations](shared/foundations.md).
  - Put surface-specific flows, state transitions, copy, and feature-scoped
    exceptions in `features/`, linking to `shared/` instead of repeating shared
    spacing, 48dp touch targets, 200% text scaling, reduced motion, or retry
    rules.
- **Describe behavior, not plumbing:**
  - Name standard Material 3 components (such as `TopAppBar`, `ListItem`,
    `FilterChip`, `OutlinedTextField`, `ModalBottomSheet`), Material theme
    roles (`SurfaceContainerLow`, `Primary`, `OnSurfaceVariant`, `Error`), and
    Lucide glyph names (such as `list-filter`, `ellipsis-vertical`) where they
    define the design.
  - Use plain semantic names for app composites (such as _shared adaptive
    panel_, _shared confirmation dialog_, _shared action menu_, _shared
    composer_) instead of internal Kotlin class or function names.
  - Describe server capabilities and workspace gates in user terms ("when model
    usage is enabled for the workspace", "when the account has no visible name
    or email") rather than HTTP routes, feature-switch keys, or JSON fields.
- **Record overrides, not defaults:** Specify the native Material 3 component
  and variant, then document only deliberate Okou values or overrides with
  their affected state, role or measurement, and scope.
- **Keep verification concise:** End feature chapters with a short
  `## Verification` list covering the key user-observable states and edge cases
  (narrow/short windows, 200% font, light/dark, RTL, reduced motion, failure
  recovery) without embedding test instructions inside normative prose or
  duplicating unit-test checklists.
- **Keep files focused and current:** Split a chapter when it accumulates
  independent domains, remove retired or unimplemented behavior in the same PR
  that changes the product, and rely on Git history for revision records.
