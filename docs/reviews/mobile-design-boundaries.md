---
title: Mobile design specification boundaries
paths:
  - mobile/design/principles.md
  - mobile/design/features
  - mobile/design/platform
  - mobile/design/shared
keywords:
  - \b(?:[Cc]oalesc\w*|[Dd]edup\w*|[Ii]dempoten\w*|[Cc]ompaction|[Oo]ut-of-order|[Ii]n[\s-]flight|[Ss]upersede[sd]?)\b
  - \b(?:[Ll]ate (?:response|lookup|result|tap)|[Ss]tale (?:response|read|tap|confirmation|dialog|save|summary))\b
  - \b(?:[Cc]urrently implemented on|[Nn]ot currently (?:shipped|synced)|[Nn]ot yet shipped|[Cc]urrent (?:iOS|Android) divergence)\b
  - \b(?:FNV-1a|U\+FEFF|ECMAScript|UTF-8 bytes|UTF-16 code units|LRU|\d+\s*(?:[KMGT]i?B|bytes)\s*/\s*\d+\s*entries)\b
  - \(\.\./features/
---

1. Does the added prose describe a **user-observable mobile product rule**
   (layout, flow, copy, accessibility, or failure recovery), or is it a
   concurrency/race-condition/cache-invalidation state machine, parser/encoding
   internal, or per-PR regression test checklist? Pure internal bug fixes should
   stay in automated tests or `docs/android/` / `docs/ios/`, not `mobile/design/`.
2. If the diff adds a platform hedge (`currently implemented on`, `not yet
   shipped`, `not currently synced`, `current iOS/Android divergence`), is it an
   intentional native platform capability (such as Liquid Glass vs. Material 3
   or Android-only OS integrations), or a temporary parity gap / incidental copy
   drift that belongs in a GitHub issue instead of permanent specification prose?
3. Does the diff repeat a rule already owned by `mobile/design/shared/` or
   append per-PR mock timing steps to `## Verification`?
4. If the diff edits `mobile/design/shared/`, is the addition a cross-surface
   rule reused across multiple screens, or a single-feature visual override,
   unmodified platform default, or implementation detail that belongs in the
   owning `features/` chapter or `docs/android/` / `docs/ios/`?

Accept concise user-visible outcomes (such as keeping edits on failure, blocking
stale writes from committing, or stating user-visible size/character limits) and
intentional platform-native callouts.

See [What belongs in `mobile/design/`](../../mobile/design/README.md#what-belongs-in-mobiledesign)
and [Authoring rules](../../mobile/design/README.md#authoring-rules).
