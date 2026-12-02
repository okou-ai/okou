/**
 * Toolbar menu triggers share the search field's frame: `neutral` already
 * draws `Input`'s height, radius and hairline, and `bg-input` takes its fill in
 * every theme, so the toolbar reads as one row of controls and stays lighter
 * than the header's page actions. The fill is opaque, so the open state is an
 * overlay like `neutral`'s hover and press.
 *
 * Below a 520px toolbar the labels drop out and each trigger becomes a 36px
 * square beside the search field (`min-w-9` with `px-2`). The toolbar row names
 * itself `@container`.
 */
export const PAGE_TOOLBAR_TRIGGER_CLASS =
  "min-w-9 shrink-0 gap-1.5 bg-input px-2 aria-expanded:bg-state-hover-overlay @[520px]:px-3";
export const PAGE_TOOLBAR_LABEL_CLASS = "hidden @[520px]:inline";
