# Okou mobile design

Use this specification when designing, implementing, and reviewing Okou Android
and iOS product UI and user-facing behavior. The specification is organized
into three layers:

1. **[Design principles](principles.md)** — Shared brand visual identity and
   five core mobile design principles governing trade-offs across Android and
   iOS.
2. **Shared design specifications (`shared/`)** — Cross-surface foundations,
   layout, components, motion, and state/feedback rules defined once and reused
   everywhere.
3. **Feature specifications (`features/`, `platform/`)** — Surface-specific
   user flows, states, shipped English copy, feature-specific icons, and
   feature-scoped exceptions linked back to `shared/`, with brief platform
   callouts only where Android and iOS intentionally differ, plus native
   single-platform capabilities under `platform/android/` and `platform/ios/`.

For engineering architecture, design-system code mapping, token/icon sync
pipelines, local storage, state ownership, security boundaries, and testing
conventions, see:

- **Android:** [Android engineering guides](../../docs/docs.md#android) and the
  [Android Design System](../../docs/android/android-design-system.md).
- **iOS:** [iOS engineering guides](../../docs/docs.md#ios) and the
  [Mobile Design System](../../docs/ios/mobile-design-system.md).

## Specification index

### 1. Design principles

| Chapter                            | Scope                                                                                      |
| ---------------------------------- | ------------------------------------------------------------------------------------------ |
| [Design principles](principles.md) | Brand visual identity and five core principles governing hierarchy, parity, context, and states |

### 2. Shared design specifications

| Chapter                                                  | Scope                                                                                      |
| -------------------------------------------------------- | ------------------------------------------------------------------------------------------ |
| [Foundations](shared/foundations.md)                     | Value sources, typography, spacing, accessibility, color roles, shared overrides, core icons |
| [Layout and navigation](shared/layout-and-navigation.md) | Panes, width caps, insets, app bars, full-screen entry, links, Back, and layout stability   |
| [Components](shared/components.md)                       | Platform component selections and Okou overrides for lists, search, forms, and panels       |
| [Motion](shared/motion.md)                               | Timing curves, page slide-over, predictive Back, in-place transitions, and reduced motion   |
| [State and feedback](shared/state-and-feedback.md)       | Data patterns, cached reads, retries, loading/empty/error states, saving, feedback, copy    |

### 3. Feature specifications

#### Workspace and home

| Chapter                                          | Scope                                                                                         |
| ------------------------------------------------ | --------------------------------------------------------------------------------------------- |
| [Workspace](features/workspace.md)               | Sign-in, cold start, workspace selection/switching, required updates, sensitive actions, sign-out |
| [Inbox](features/inbox.md)                       | Home controls, filters, chat and Project rows, gestures, chat management, and Undo  |
| [Projects](features/projects.md)                 | Project forms, computer folders, moving chats, ordering, archiving, and deletion    |
| [Workspace search](features/workspace-search.md) | Unified omnibox hub, Home-to-Search transition, blank search, and results           |
| [For You](features/for-you.md)                   | Inbox entry, unread dot, card deck and dock, custom directions, dismissal, reminders |

#### Chat and mail

| Chapter                                                                | Scope                                                                                         |
| ---------------------------------------------------------------------- | --------------------------------------------------------------------------------------------- |
| [Conversation](features/conversation.md)                               | Transcript, app bar, reading, run activity, recovery, reply actions, Find, and Chat resources |
| [Conversation content](features/conversation-content.md)               | Inline references, quotes, voice, attachments, Markdown, math, tables, media, code, diagrams  |
| [Conversation cards](features/conversation-cards.md)                   | Links, Result cards, Deliverables, workflow recaps, action cards, and approval sheets         |
| [Conversation approvals](features/conversation-approvals.md)           | Browser/device/connector/banking permissions, Google/Gmail approvals, and billing handoffs    |
| [Conversation interactive cards](features/conversation-interactive-cards.md) | Browser previews and input forms, MCP forms and questions, Options cards, and Gmail picker |
| [Mail review](features/mail-review.md)                                 | Single-draft and batch mail review, bounce breakdown, selection, and bulk actions             |
| [Composer](features/composer.md)                                       | Input, short windows, keyboard, voice, quotes, reply forks, and Project targets               |
| [Composer tools](features/composer-tools.md)                           | Add to chat, templates, visualization, model entry, workflows, skills, and mentions           |
| [Drafts and delivery](features/drafts-and-delivery.md)                 | Drafts, cross-device references, system share, attachments, send, queue, and Stop             |

#### Tools and computers

| Chapter                                            | Scope                                                                                       |
| -------------------------------------------------- | ------------------------------------------------------------------------------------------- |
| [Workflows](features/workflows.md)                 | Workflow catalog, detail, editor, chat automations, Automation Queue, and schedule editor   |
| [Connectors](features/connectors.md)               | Connector catalog, service detail, accounts, access policy, firewall, authorization   |
| [Custom connectors](features/custom-connectors.md) | Custom HTTP and MCP connector creation, editing, sharing, deletion, and presentation  |
| [Computers](features/computers.md)                 | Okou Cloud Computers concurrency, device catalog, setup, presence, access, and sharing |
| [Remote sessions](features/remote-sessions.md)     | Full-window remote desktop, desktop tools, remote terminal, and session recovery      |

#### Artifacts and sharing

| Chapter                                          | Scope                                                                                 |
| ------------------------------------------------ | ------------------------------------------------------------------------------------- |
| [Artifacts](features/artifacts.md)               | Catalog, preview access, Details, continuous browsing, Find and Quote                 |
| [Document viewers](features/document-viewers.md) | Markdown, text/code/JSON, structure views, tabular CSV/TSV & SQLite, diffs, archives |
| [Media viewers](features/media-viewers.md)       | Images, Image details, video and audio, PDFs, hosted websites and presentations       |
| [Sharing](features/sharing.md)                   | Shared link-visibility contract, conversation snapshots, artifact export & access     |

#### Settings and system

| Chapter                                    | Scope                                                                           |
| ------------------------------------------ | ------------------------------------------------------------------------------- |
| [Settings](features/settings.md)           | Navigation, preferences, Proactive services, usage filters, tools and licenses  |
| [Models](features/models.md)                         | Model picker, subscriptions & limits, usage resets, and subscription token usage       |
| [Credits](features/credits.md)                       | Read-only credit balance, member balances, and credit usage                            |
| [Notifications](features/notifications.md)           | Notification setting, permission timing, tray appearance, tap routing, and sync        |
| [Home screen](features/home-screen.md)               | Quick-entry routing, App Shortcuts, Control Center / QS Tiles, and home/lock widgets   |
| [Developer options](features/developer-options.md)   | Build commit, feature switches, run debug logs, and Android push diagnostics           |

#### Platform-only native capabilities

| Platform | Chapter                                        | Scope                                                                 |
| -------- | ---------------------------------------------- | --------------------------------------------------------------------- |
| Android  | [App updates](platform/android/app-updates.md) | Settings indicator, Play and APK downloads, installation and recovery |
| Android  | [This phone](platform/android/this-phone.md)   | Linking, availability, background sessions and folder access          |

## What belongs in `mobile/design/`

Keep this directory strictly focused on **user-observable mobile product design
and interaction contracts** that guide designers, engineers, and reviewers
across Android and iOS.

| Belongs in `mobile/design/`                                                    | Belongs elsewhere                                                                                                   | Authoritative home                                                                                                                           |
| ------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------- |
| Durable brand and mobile UX principles                                         | Engineering architecture, state-graph ownership, module layering, and concurrency rules                             | [`docs/android/`](../../docs/docs.md#android) and [`docs/ios/`](../../docs/docs.md#ios)                                                      |
| Visual foundations and platform component choices                              | Token/Lucide generation scripts, Compose/SwiftUI package layout, code mapping, and Debug Catalogs                   | [`docs/android/android-design-system.md`](../../docs/android/android-design-system.md) and [`docs/ios/mobile-design-system.md`](../../docs/ios/mobile-design-system.md) |
| Deliberate Okou geometry, color, and typography overrides                      | Verbatim recitations of unmodified Material 3 or Apple HIG default dimensions, alphas, or internal tokens           | Platform UI libraries and source                                                                                                             |
| User-facing flows, layout rules, copy, states, recovery, and accessibility     | HTTP methods/endpoints, URL schemes, internal feature-switch keys, raw API JSON field names, and host regexes       | API contracts, server schemas, and source code                                                                                               |
| User-visible outcomes of errors, retries, and stale access                     | Concurrency, race-condition, retry-coalescing, stale-response, cache-invalidation, and state-machine bug-fix specs  | Automated tests, source code, and [`docs/android/`](../../docs/docs.md#android) / [`docs/ios/`](../../docs/docs.md#ios)                      |
| Semantic component roles and product-level motion/timing intent                | App-private Kotlin/Compose or Swift/UIKit class, view, style, composable, modifier, drawable, or SDK names          | Self-explanatory source and the Android / iOS design-system guides                                                                           |
| Disposable-cache user effects (e.g., offline reuse, revocation clearing)       | Low-level storage paths, byte/LRU caps, encoding/hash/parser internals, and third-party media/PDF/WebView APIs      | [`docs/android/android-local-storage.md`](../../docs/android/android-local-storage.md), [`docs/ios/ios-development.md`](../../docs/ios/ios-development.md), and source |
| Concise user-observable verification criteria (~5–8 bullets per chapter)       | Per-PR regression test checklists, synthetic mock-timing/interception recipes, and trigonometric/frame-race math    | Automated tests, [`docs/android/android-testing.md`](../../docs/android/android-testing.md), and [`docs/ios/ios-testing.md`](../../docs/ios/ios-testing.md) |
| One unified mobile product contract (+ intentional native platform callouts)   | Incidental cross-platform copy drift, known UI bugs, and temporary parity gaps ("currently Android-only")           | Owning parity/bug GitHub issue or PR                                                                                                         |
| Current shipped product design (or active design in the same PR)               | Unimplemented future research, phased rollout roadmaps, historical baseline versions, and task changelogs           | Git history or the owning GitHub issue/PR                                                                                                    |

## Maintaining the specification

Both Android and iOS implementations follow this specification. Before adding
mobile product UI or changing its user-observable layout, interaction, copy, or
product contract, update the relevant chapter and its verification criteria,
then implement and verify against the spec. Design and implementation may share
one PR.

**When not to edit `mobile/design/`:** Do not modify this directory for pure
concurrency, race-condition, retry-coalescing, cache-invalidation, encoding,
parser, transport, or internal state-machine bug fixes that leave user-visible
information architecture, layout, copy, and product rules unchanged. Express
those invariants in automated tests or the platform engineering guides under
`docs/android/` and `docs/ios/`.

### Authoring rules

- **Write in English** and use the exact shipped English copy for user-facing
  labels, buttons, empty states, and error messages across Android and iOS.
- **Place every rule in one layer only:**
  - Put cross-app brand identity and UX trade-offs in [principles.md](principles.md).
  - Put reusable cross-surface geometry, typography, semantic color roles,
    shared color/typography/touch-target overrides, motion, retries, feedback,
    and copy patterns once in `shared/`. Do not duplicate exhaustive feature
    lists or register single-feature visual overrides in `shared/`.
  - Put surface-specific flows, state transitions, copy, feature-specific
    icons, and feature-scoped visual, layout, or touch-target exceptions in
    `features/` (or `platform/` for single-platform native capabilities),
    linking to `shared/` instead of repeating shared spacing, touch targets,
    200% font scaling / Dynamic Type, reduced motion, or retry rules.
  - Keep Android-only or iOS-only native OS capabilities in `platform/android/`
    or `platform/ios/`. Keep cross-platform product features in `features/` even
    when only one client has shipped them yet.
- **Write one mobile contract, not two parallel implementation logs:**
  - Author feature prose in platform-neutral language and units (`16`-unit
    insets, semantic roles, plain composite names) so Android and iOS read as
    peer clients of one product contract rather than subordinate copies.
  - [Compare outcomes](../../REVIEW.md#documentation-scope) across the affected
    platforms and entry points before generalizing a rule. If a condition
    changes what users see, keep, or can do next, state it alongside the
    outcome in the owning chapter.
  - Add brief `Android` / `iOS` callouts only where platform-native mechanics
    intentionally differ (for example, Liquid Glass vs. opaque flat tonal
    surfaces, navigation/Back mechanics, system sheets/menus, or two-pane
    layouts). Do not codify incidental copy drift, known bugs, or temporary
    parity gaps ("currently implemented on Android", "not yet shipped on iOS")
    as permanent specification rules—track those in GitHub issues instead.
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
    function names.
  - Describe server capabilities and workspace gates in user terms ("when model
    usage is enabled for the workspace", "when the account has no visible name
    or email") rather than HTTP methods/routes, feature-switch keys, or JSON
    fields.
- **Record overrides, not defaults:** Specify the native platform component and
  variant, then document only deliberate Okou values or overrides with their
  affected state, role or measurement, and scope.
- **Keep verification concise:** End feature chapters with a concise
  `## Verification` list (target ~5–8 bullets) covering key user-observable
  states and edge cases (narrow/short windows, 200% font / large Dynamic Type,
  light/dark, RTL, reduced motion, failure recovery). Never embed test
  instructions inside normative prose, reference Debug Catalogs, or append
  per-PR concurrency/mock regression checklists.
- **Keep files focused and current:** Split a chapter when it accumulates
  independent domains or grows unwieldy, remove retired or unimplemented
  behavior in the same PR that changes the product, and rely on Git history for
  revision records.
