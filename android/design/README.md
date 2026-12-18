# Okou Android design

Use this specification when designing, implementing, and reviewing Android
product changes. Shared chapters define reusable behavior and appearance.
Feature chapters define the interactions, variants, and exceptions for each
surface. The [Android engineering guides](../../docs/docs.md#android) cover
development and implementation conventions.

## Design principles

- **Optimize common tasks first.** Make frequent actions easy to find and
  complete. Judge visual hierarchy, spacing, and balance at default window and
  font sizes. In narrow or short windows, in split screen, or at large font
  sizes, the layout may reflow and look less balanced. Verify that people can
  still read the content, reach the controls, and complete the task. Revisit
  the task when exceptions begin to complicate the path.
- **Keep exceptional cases simple.** Start with the simplest behavior that
  meets the user's needs. Reuse standard interactions, platform behavior,
  and existing recovery paths. Accept minor limitations in uncommon cases
  when the task remains usable and safe. Add special handling only when the
  user benefit justifies the complexity. Protect data, permissions,
  accessibility, and irreversible actions.
- **Keep similar interactions consistent.** Reuse components, copy, visual
  specifications, and motion for the same purpose. Define a shared rule once
  and document the reason and scope of a deliberate exception.
- **Prefer native Android behavior.** Start with platform APIs, official
  libraries, and component defaults. Where they fall short, consider a
  maintained community library. Discuss custom implementations with
  substantial complexity or trade-offs before building them.
- **Preserve the user's context.** Retain usable content, reading position,
  drafts, and focus through loading, refresh, resize, and Back. Keep gesture
  motion continuous within the viewport and honor reduced motion.
- **Choose a data pattern for each operation.** Specify when feedback appears,
  when the result takes effect, and what the UI preserves on failure or pending
  confirmation. Document feature-specific exceptions against the shared rules.
- **Recover automatically where safe.** Keep safe retries in the background.
  Explain a required wait, outcome, or next action near its origin. Explain
  the object, scope, and impact of deletion, authorization, or public sharing.
  Offer Undo where the reversal is safe.
- **Share the product contract across Android, Web, and iOS.** Treat confirmed
  server state as authoritative and use the same business semantics across
  clients. Base entries, available choices, and visible content on current
  permissions, capability, and data.

## Shared specifications

| Chapter                                                  | Scope                                                                                 |
| -------------------------------------------------------- | ------------------------------------------------------------------------------------- |
| [Layout and navigation](shared/layout-and-navigation.md) | Panes, insets, short windows, entry screens, Back, and focus restoration              |
| [State and feedback](shared/state-and-feedback.md)       | Cache, loading, retries, write outcomes, feedback, and Undo                           |
| [Components](shared/components.md)                       | Native variants, tokens, geometry, accessibility, motion, icons, and color exceptions |

## Features

| Chapter                                                    | Scope                                                                    |
| ---------------------------------------------------------- | ------------------------------------------------------------------------ |
| [Workspace](features/workspace.md)                         | Sign-in, cold start, selection, switching, and access recovery           |
| [Inbox](features/inbox.md)                                 | Home, chat list, Projects, filters, and workspace search                 |
| [For You](features/for-you.md)                             | Entry, unread count, paging, composition, feedback, and credit reminders |
| [Conversation](features/conversation.md)                   | Message reading, read state, run feedback, recovery, and message actions |
| [Composer](features/composer.md)                           | Input, drafts, attachments, references, delivery, and Project targeting  |
| [Workflows](features/workflows.md)                         | Workflow directory, editor, schedules, and automations                   |
| [Connectors](features/connectors.md)                       | Discovery, accounts, authorization, and member access policies           |
| [Artifacts and sharing](features/artifacts-and-sharing.md) | Artifacts, original images, previews, saving, sharing, and access        |
| [Settings](features/settings.md)                           | Appearance, language, preferences, models, credits, and email            |
| [Home screen](features/home-screen.md)                     | App Shortcuts, Quick Settings Tiles, widgets, and quick-entry routing    |
| [App updates](features/app-updates.md)                     | Checking, downloading, installing, and required updates                  |

## Maintaining the specification

The Android implementation follows this specification. Before adding product
UI or changing its specified behavior or presentation, add or update the
relevant design section and acceptance scenarios. Then implement and verify
the change against the specification. Design and implementation may share a PR.

Write the specification and its UI examples in English. Use the existing
Android English copy for shipped controls.

Record the native component and variant where they affect the design. Use the
library default for standard color, sizing, and interaction parameters. Record
each deliberate override with the affected state, theme role or measurement,
and where it applies. Link to a shared rule from each feature that uses it.
Describe verifiable states and transitions as written acceptance scenarios.
Use Git history for design revisions.

The migration baseline is the
[published Android design v527](https://dpl-b59177d4-5c48-417a-8249-2c215429215f.okou.app).
