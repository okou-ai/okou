---
title: Custom controls and style overrides
paths:
  - turbo/apps/platform/src/views
  - ":(exclude)*/__tests__/*"
  - ":(exclude)*/css/vendor/*"
keywords:
  - ^(?!import\s+type\b).*\bfrom\s+["']@base-ui/react(?:/|["'])
  - (?:^|\s)role\s*=\s*["'](?:button|link|checkbox|switch|radio|radiogroup|combobox|listbox|option|menu|menuitem|tab|tablist|dialog|tooltip)["']
  - \[&\S*\[(?:data-slot|role)=
  - \!important\b
  - (?:^|[\s"'`:])(?:![a-z]+-[\w-]+|[a-z]+-[\w-]+!)(?=[\s"'`]|$)
---

1. Can native HTML or a shared `@okouai/ui` component express the interaction?
   Compare the final element, keyboard behavior and accessible name with the
   shadcn and Base UI examples before rebuilding a control with ARIA or a
   lower-level primitive.
2. Which existing style is the caller overriding? Try removing the conflict
   or using a variant, public slot or Tailwind utility before reaching into
   descendants or forcing precedence.

Accept a primitive the library does not wrap or a documented slot adjustment
when it preserves the component's behavior.

See [Before overriding a component](../app/styles.md#before-overriding-a-component)
and [Base UI composition](../app/styles.md#semantic-elements-and-base-ui-composition).
