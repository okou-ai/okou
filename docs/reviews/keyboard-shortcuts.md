---
title: Global keyboard shortcuts
paths:
  - turbo/apps/platform/src
  - ":(exclude)*/__tests__/*"
  - ":(exclude)*.test.*"
  - ":(exclude)*.spec.*"
keywords:
  - ["'`](?:[Mm]od|[Cc]trl|[Aa]lt|[Ss]hift|[Mm]eta|[Cc]md|[Cc]ommand|[Cc]ontrol)\+[^"'`]+
  - ["'`][Ff](?:[1-9]|1\d|2[0-4])["'`]
  - (?:\baddEventListener\s*\(\s*|^)["']keydown["']\s*,
  - \.onkeydown\s*=
  - \.(?:meta|ctrl|alt|shift)Key\b.*\.(?:code|key)\b|\.(?:code|key)\b.*\.(?:meta|ctrl|alt|shift)Key\b
  - \bmatchShortcut\s*\(
---

1. Does an app command use a registered action in `setupGlobalShortcut`?
   Check that remapping or clearing it updates the handler, Keyboard settings,
   help and hints together. For a fixed or numbered action, why must the
   binding stay fixed, and can a user override collide with it?
2. Does a direct key handler belong to a focused control, editor, dialog or
   remote session? Keep those interactions local. Check that a new document
   listener cannot steal input or fire a global action twice.

See [UI interaction contracts](../app/styles.md#ui-interaction-contracts).
