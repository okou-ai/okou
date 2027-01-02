# App style guide

The App design system has one component-facing styling API: Tailwind utilities.
Business components in `turbo/apps/platform` and shared components in
`turbo/packages/ui` must compose utilities directly, normally through
`className`, `cn()`, or `cva()`.

First-party CSS class selectors are not a second component API. New CSS modules,
`<style>` elements, runtime stylesheet injection, and CSS-in-JS are subject to
the same boundary because they otherwise bypass Tailwind and the token system.

## Before overriding a component

Start with the [shared component](../../turbo/packages/ui/src/components/ui/)
and its props, slots and variants. Compare its implementation with the
relevant shadcn `base-vega` example and the public API of the
[installed Base UI version](../../turbo/pnpm-lock.yaml). Check whether an
existing Tailwind utility or token already expresses the layout or style.

Trace the failure from the caller through the wrapper to the rendered element.
Remove the conflicting customization before adding another one. For example,
if a menu loses focus on close, check whether its trigger stays mounted and
receives the primitive's ref and props. Fix a dropped ref at the wrapper.
Scheduling another `.focus()` can steal focus from the next dialog.

When the standard behavior cannot meet a requirement, explain the gap in the
code or PR. Keep the exception with the component that owns that behavior and
verify both the exception and the ordinary path.

## Where to look

Building something:

| You are doing this                                        | Read                                                                                                                                                                            |
| --------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Drawing a border, a rule or a separator                   | The hairline tokens in [Sources of truth](#sources-of-truth), then [Horizontal hairline rules](#horizontal-hairline-rules) or [The all-round hairline](#the-all-round-hairline) |
| Building a card, panel or page surface                    | [Page surfaces](#page-surfaces)                                                                                                                                                 |
| Building a badge, tag or chip                             | [Inline badges](#inline-badges)                                                                                                                                                 |
| Showing what a message carries before it is sent          | [Composer attachments](#composer-attachments)                                                                                                                                   |
| Building a dropdown, menu or select row                   | [Menu and select rows](#menu-and-select-rows)                                                                                                                                   |
| Putting an icon tile or fill inside a hoverable row       | [Fills inside interactive rows](#fills-inside-interactive-rows)                                                                                                                 |
| Building a button or a select                             | [Neutral button and select variants](#neutral-button-and-select-variants)                                                                                                       |
| Making something clickable, or choosing its cursor        | [Cursor](#cursor), [Semantic elements and Base UI composition](#semantic-elements-and-base-ui-composition)                                                                      |
| Building a dialog, sheet or scrolling body                | [Icon controls and dialog bodies](#icon-controls-and-dialog-bodies), [Dialog viewport ownership](#dialog-viewport-ownership)                                                    |
| Adding a workspace sidebar row or action                  | [Workspace sidebar](#workspace-sidebar)                                                                                                                                         |
| Building a card inside the chat transcript                | [Chat transcript cards](#chat-transcript-cards)                                                                                                                                 |
| Adding an overlay, fullscreen panel or action bar         | [Floating layers and portal ownership](#floating-layers-and-portal-ownership)                                                                                                   |
| Building the composer, or a surface that stands in for it | [The composer card surface](#the-composer-card-surface)                                                                                                                         |
| Adding a scroll area                                      | [Chat scrollbars](#chat-scrollbars)                                                                                                                                             |
| Adding motion, or handling reduced motion                 | [Animated layers](#animated-layers)                                                                                                                                             |
| Styling on an ancestor's hover or focus                   | [Ancestor state without the hover media query](#ancestor-state-without-the-hover-media-query)                                                                                   |
| Reproducing an exact color or gradient                    | [Literal colors and gradients](#literal-colors-and-gradients)                                                                                                                   |
| Keeping a color the same in Dark                          | [Colors that stay fixed across themes](#colors-that-stay-fixed-across-themes)                                                                                                   |
| Spacing a control against the top edge of its surface     | [Top-edge clearance](#top-edge-clearance)                                                                                                                                       |
| Showing a product illustration                            | [Product illustrations](#product-illustrations)                                                                                                                                 |
| Drawing artwork rather than chrome                        | [Illustration strokes](#illustration-strokes)                                                                                                                                   |
| Choosing a page layout or covering the viewport           | [Page layouts](#page-layouts)                                                                                                                                                   |
| Adding a token or a variant                               | [Token and variant governance](#token-and-variant-governance)                                                                                                                   |
| Adapting third-party or generated DOM                     | [Exception boundary](#exception-boundary), [Third-party attribution of borrowed class names](#third-party-attribution-of-borrowed-class-names)                                  |
| Styling hosted Clerk authentication                       | [Clerk customization](#clerk-customization)                                                                                                                                     |
| A style check failed                                      | [Enforcement and feedback](#enforcement-and-feedback)                                                                                                                           |

Changing one of these surfaces — read its note first, because each one records a
cascade or environment constraint that is not obvious from the markup:

| Surface                                             | Note                                                                                                                        |
| --------------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------- |
| Chat message bubble, or a Markdown frame inside one | [Chat message bubbles](#chat-message-bubbles)                                                                               |
| Chat thinking indicator, skeleton or shimmer        | [Chat thinking states](#chat-thinking-states)                                                                               |
| Markdown card slot                                  | [Markdown card block spacing](#markdown-card-block-spacing)                                                                 |
| Markdown code fence copy control                    | [The Markdown code-fence copy control](#the-markdown-code-fence-copy-control)                                               |
| Mermaid diagram fallback                            | [The Mermaid fallback fence](#the-mermaid-fallback-fence)                                                                   |
| Toast                                               | [Toast styling under an unlayered stylesheet](#toast-styling-under-an-unlayered-stylesheet)                                 |
| Table header                                        | [Table header rules and the global scrollbar treatment](#table-header-rules-and-the-global-scrollbar-treatment)             |
| Sidebar copy or nav rail                            | [Sidebar copy and nav chrome under the gradient color themes](#sidebar-copy-and-nav-chrome-under-the-gradient-color-themes) |
| Workspace pane background                           | [The workspace canvas](#the-workspace-canvas)                                                                               |
| Any card radius or shadow token                     | [Card geometry at the document root](#card-geometry-at-the-document-root)                                                   |
| Scrim or a fixed cover in a standalone PWA          | [The standalone PWA fixed cover](#the-standalone-pwa-fixed-cover)                                                           |
| Color-theme preview swatch                          | [App palette previews](#app-palette-previews)                                                                               |

## Final state

The goal is zero first-party CSS class selectors for business styling.
Preventing growth is an interim guardrail, not completion of this goal.

- Business and shared UI components use Tailwind utilities and semantic
  component variants. They neither define nor depend on first-party styling
  classes, including classes that wrap `@apply`.
- First-party selectors, their class dependencies, and component-owned inline or
  injected styles are eliminated.
- Runtime behavior and tests use semantic roles, accessible names, refs,
  `data-*` hooks, or documented component slots instead of querying styling
  classes.
- Remaining handwritten CSS is limited to centrally managed design variables and
  tokens, explicitly allowlisted global environment rules, and explicitly
  allowlisted third-party DOM adapters. These exceptions do not authorize
  business styling.
- Every environment or adapter exception has an exact scope, owner, rationale,
  and removal condition. Third-party entries also identify the upstream DOM
  owner; vendored stylesheets are pinned to their exact content hash.
  Directory-wide ignores and class-prefix exemptions are not allowed.
- The design system has a documented ownership chain from primitive variables to
  semantic tokens, Tailwind utilities, and component variants, including naming,
  theme mapping, introduction, change, deprecation, and review. Components reuse
  that contract instead of creating a parallel variable or token registry.
- Lint and agent instructions enforce the same boundary. Failures direct
  contributors to this guide and the underlying fix; business selectors cannot
  be authorized by disabling lint or adding an allowlist entry.

Passing the current lint establishes compliance with the guardrail.

## Sources of truth

| Concern                                         | Source of truth                                                                    | Consumer contract                                                            |
| ----------------------------------------------- | ---------------------------------------------------------------------------------- | ---------------------------------------------------------------------------- |
| Primitive and runtime theme values              | `turbo/packages/ui/src/styles/globals.css` under `:root` and `[data-theme="dark"]` | Referenced through semantic variables, not directly from components          |
| Tailwind design tokens                          | Shared `@theme` definitions in `turbo/packages/ui/src/styles/globals.css`          | Utilities such as `bg-background`, `text-muted-foreground`, and `rounded-lg` |
| App-only semantic tokens                        | `@theme` in `turbo/apps/platform/src/views/css/index.css`                          | Named utilities for an App domain concept; promote to UI when shared         |
| Component variants                              | TypeScript component APIs and `cva()` definitions                                  | A bounded set of semantic props and Tailwind utility combinations            |
| Global environment and generated DOM adaptation | `turbo/style-allowlist.json`                                                       | Infrastructure-only exception with exact selector or injection fingerprint   |

Token names describe meaning rather than a page or component. A reusable
interaction state, surface, foreground, border, radius, or typography decision
belongs in the shared token layer. A product-specific data visualization
category may remain App-only until another product consumes it. Theme
differences are assigned at the primitive/runtime variable layer; components
continue to use the same semantic utility in both themes.

Components must not introduce local CSS variables as an alternate token
registry. A runtime value that is genuinely computed by the component may use a
narrowly named custom property as data, while its visual semantics still come
from Tailwind utilities and registered tokens.

The product draws lines at two weights, and a component picks between them by
what the line is doing, not by which state it is in.

One hairline serves the whole product. `--default-border-width` in the shared
`@theme` is 0.5px, and Tailwind's bare `border`, `border-t`, `border-x`,
`divide-y`, and their siblings all read it, so a component asks for "a border"
and the system decides how thick it is. Components must not hand-write a width:
an arbitrary bracketed width, or a literal width inside a `style` prop, is a
second registry for a decision this token already owns, and the two round to
different device-pixel counts wherever the device scale is odd.
`no-restricted-syntax` in `eslint.style.config.mjs` rejects both, and the two
files that legitimately spell a width turn the rule off by name with their own
reason: both pin a whole pixel, the chat card against the repaint a fractional
border shows when its content resolves.

This is a real hairline, not a rounding no-op. On a 2x display 0.5px paints one
device pixel where 1px paints two, so every bare border carries half the ink it
used to; layout is unaffected, because the used value is still rounded to whole
pixels. Colour has to carry what the width no longer does, which is why
`--border` sits one stop darker than the surface ramp's lightest step:
`gray-200` was calibrated for a 1px line and stops reading on a near-white card
at half the thickness.

`--border-width-emphasis` is 1.5px, and it is for one thing: a line drawn
against artwork, where the hairline would read as part of the picture instead of
as chrome. A boundary around something that already reads takes the hairline.
Today that rule covers three kinds of line. The first is selection on a tile
whose content is a picture — a chart silhouette, an avatar look, a template
preview — where selection cannot be carried by a fill, because the artwork owns
the interior, nor by the label, because it sits outside the box. The edge is all
that is left, and a hairline cannot do it: one device pixel appearing at the rim
of a filled tile reads as an antialiasing artifact, not as a state. The second is
a mark laid over artwork that needs a ring to stay legible against whatever is
behind it, such as a count badge on a preview. The third is
a ring that marks artwork as the product's own and actionable, such as the
account avatar's editable ring in `settings-tab.tsx`, which carries no selected
state because it is never not emphasized. Consumers read it through
`border-(length:--border-width-emphasis)`, the same way the surface and
illustration widths are read.

1.5px is not a new value. It is what `--stroke-width-icon` already draws at, so
an emphasized edge and an icon stroke are one weight expressed in two units —
the icon token is unitless because it resolves in SVG user space.

In the tile case this is a width for the whole surface, not for its selected
state. **A selection must never change an element's metrics**, so the resting
branch carries the same width in `border-transparent` and only the colour is
stateful; a token named for the state would invite `selected &&
"border-[1.5px]"`, which reflows the tile and shifts its siblings. This is the
same rule that keeps a selected chip's font weight on its base class, and the
generalization of "Keep the border width constant across interaction states"
below from focus to selection.

Everything that is text plus a fill — pills, chips, menu rows, table rows, plan
cards — keeps the shared hairline in both states and recolours it to
`border-primary`. Selection is never a ring: `ring-*` belongs to the focus
indicator, which the large majority of its usages already spell as
`focus-visible:ring-2`, and a selected row that also draws a ring gives a
keyboard user two rings fighting on one element. Selection owns the border,
focus owns the ring. A ring on an element that has no selected state is not a
selection ring and is unaffected — the account avatar's halo stays, because
nothing about it changes when the user picks something.

Template gallery artwork keeps its existing hairline and clipping box. A
borderless frame carries an absolute, pointer-transparent pseudo-element with
the constant emphasis border width: transparent at rest, `border-primary` when
selected. The selected border covers the hairline without shrinking the image
or changing the caption or grid metrics. Preview buttons draw their focus ring
outside this frame; secondary Use buttons retain their own focus ring. Text-only
workflow cards recolour their existing hairline instead.

`border-0` stays available, and so does a literal `border-2` for geometry that is
not a boundary at all — a dashed drop target, a spinner's ring, the inset that
shapes a switch track. Those express a different decision rather than a competing
value for the same one. Selection is not on that list.

A third token covers the case neither of those can. `--border` and `--divider`
are both measured against the page canvas, and `--divider` is pinned to
`gray-200` in every theme; the gradient color presets also keep `gray-200` for
`--border`. The filled surfaces that carry their own rules are `gray-200`
themselves, so under those presets a rule reading either neutral token resolves
to its own background and disappears. `--border-on-fill` is one step off that
fill rather than off the canvas. Use `border-border-on-fill` for a border or
rule drawn on a filled surface, and keep `border-border` for one drawn on the
canvas or a card. It equals `--border` in the neutral themes, so adopting it
changes nothing there.

Borders and rules are separate decisions with separate tokens. `--border` is for
real borders, which follow `--default-border-width`. `--divider` is the lightest
neutral rule — separators, `h-px` / `w-px` hairlines painted as backgrounds, and
resting rail ticks. Those are sized explicitly, so they never lost thickness to
the border hairline and must not inherit its compensating darkening. Use
`bg-divider` for a painted rule and `border-border` for an actual border; do not
reach for a raw ramp stop such as `border-gray-200` for either, because that
bypasses both decisions.

Color-theme presets in the App stylesheet share their anchor and companion
colors between picker swatches and workspace ambience. Daydream uses cool blue
and violet, while Cotton sky uses pastel pink and blue. Each preset's hue and
ring values keep semantic surfaces, selected states, and focus indicators
aligned with that palette in Light/Dark.

A preset lends its hue to the neutral ramp but never moves a stop's lightness:
each gray stop keeps the OKLab lightness of the product's own stop and takes the
preset hue at a capped chroma, about 0.003 OKLCH on surfaces and 0.008 on lines
and copy. `--border`, `--divider`, `--border-on-fill` and `--muted` are not
overridden, so they point at the same stops the product's own palette uses and
switching palettes recolours a line without making it heavier.

The picker's first option, `default`, is the product's own palette rather than
another preset. `signals/theme.ts` writes no palette attribute while it is
selected, so every token keeps the shared Amber-on-Linen values and none of the
`[data-gradient-color-themes]` rules key in — the interface is byte-identical to
the unthemed shell. Its `[data-color-theme="default"]`
rule therefore declares only an anchor and a companion, for the one element that
does carry the attribute: the picker's own swatch. Neither is a designed colour:
both are `primary-300`, the brand stop the interface already paints with, so the
swatch shows the state it selects rather than a palette invented to represent
it. Repeating the stop is also what removes the gradient — the shared preview
gradient interpolates between two identical colours and resolves to one flat
brand fill, which is correct, because the default state has no second colour and
no gradient to show. The picker marks the selected option with its ring border
and a check only, so no option's selected card reads heavier than another's.

When a preset carries the palette attributes on the document, each preset's HSL primary
value supplies both its anchor color and the shared `--primary` token. Primary
actions, including portaled dialog buttons, immediately use that fill and the
preset's `--primary-foreground`. The label colour is chosen per fill by APCA,
not inherited from the Amber brand: Amber is too light for white, so it takes
Ink, but a mid-tone red or blue reads white even where the WCAG 2 ratio would
pick black. Labels clear Lc 60, and a dark label is Ink, never pure black. A
fill under 3:1 against the dark card supplies a lifted
`--okou-color-theme-primary-dark` stop with its own re-chosen label; the other
presets repeat their light values. Hover and pressed fills follow the shared
rule, mixing the fill toward `--black`, so a hover never changes hue. Disabled
buttons retain the shared opacity treatment. Removing the document's
color-theme attributes restores the shared Amber primary tokens.

The preset also supplies `--primary-400`, because one filled control reads that ramp stop rather than `--primary`. The checked `Switch` track takes 400 so it sits one step darker than the brand stop, which is what keeps a 44x24 fill reading as a fill on a near-white card; `Checkbox` and `Radio` are small enough to take `--primary` directly. A preset has a single anchor and no ramp, so pointing the stop at that anchor puts the checked toggle on the same fill as every other filled control instead of leaving it Amber under every palette. This is the same move the presets already make on the gray ramp, and it is confined to the one stop with a consumer.

`--brand-text`, `--brand-text-hover` and `--brand-subtle` are the interface's
accent text and its wash: links, ghost and link button labels, highlighted
icons, the slash marker and quest counters. A preset
repoints all three at its own hue, because an Amber accent under a blue or pink
palette read as a second colour system. A preset has a single anchor and no
ramp, so the stops are built the way `--nav-copy` is — the preset's hue at a
fixed saturation, and a lightness chosen to clear 4.5:1 on the card and on the
wash in Light and Dark. The brand mark and the brand neutrals below are artwork
and stay fixed. The label of a selected or pressed control has its own token,
`--selected-foreground`, which reads `--brand-text` in both themes and so
follows the preset without an override of its own. Reach for
`text-selected-foreground` for the label of a control that carries
`aria-pressed` or a selected state on the primary wash, and for
`text-brand-text` for other accent text.

Text selection has its own token, `--selection`, read only by the global
`::selection` rule with `--foreground` as the label. The wash above sits at the
selected row's lightness, so a highlighted range on the current chat read as
unselected. `--selection` is set to stay visible on the selected row in Light
and Dark: the shared values (an Amber stop in Light, a lifted brown in Dark)
live in `globals.css`, and the App stylesheet gives the gradient palettes a
shared stop on their hue. HSL lightness is not perceptual, so a palette whose
hue reads too light or too dark at that stop supplies
`--okou-color-theme-selection` or `--okou-color-theme-selection-dark` in its
own block, and the shared stop reads it with its own value as the default.
The label keeps at least 4.5:1 on the fill in every palette.

The brand neutrals — `brand-charcoal`, `brand-dark-gray`, `brand-gray`,
`brand-silver`, `brand-light-gray` and `brand-off-white` — are the neutral
column of the brand guidelines' Color Shades, adopted verbatim. They are artwork
colours rather than chrome: declared once at `:root`, they keep their value in
Dark and under every colour theme, the way the brand mark keeps Amber. Reach for
them where the brand itself is drawn, such as an illustration, a brand panel or
marketing artwork reproduced in the App, and keep the gray ramp for surfaces,
text and borders. The ramp already sits on the brand anchors (Off White at
gray-100, Silver at gray-400, Charcoal at gray-950, each within ΔE 1 in OKLab).
The in-between shades do not meet the ramp's rules — Gray is 2.6:1 on the
`gray-200` sidebar rail, under the 3:1 UI floor, and Dark Gray is not neutral —
so a brand neutral never stands in for a gray stop.

Auxiliary controls and previews revealed by hover or keyboard focus change
opacity immediately. Do not add opacity transitions to message actions, sidebar
controls, card overlays, or similar contextual affordances; temporary
compositing layers can cause nearby content to flicker in Safari. Preserve their
layout, focus visibility, touch behavior, and pointer-event rules. This does not
remove loading or popup lifecycle animations. The shared scrollbars follow Base
UI's official fade behavior, documented under
[Chat scrollbars](#chat-scrollbars).

Name the properties that animate, such as `transition-colors` or
`transition-[scale,border-color]`. Lint rejects `transition-all`, because it also
animates properties that nobody chose: layout, a focus ring, or a theme change.

## Token and variant governance

New tokens must represent a reusable semantic decision, have a documented
consumer contract, and define their light and dark theme behavior in the
canonical stylesheet. Shared tokens and variants belong to `@okouai/ui`;
App-only tokens belong to the App token layer. A new alias for one component's
hard-coded values is not a token contract.

Token and variant changes are reviewed at their owning layer together with
affected consumers and theme behavior. A rename or semantic change must update
those consumers; deprecated names are removed when their consumers have
migrated, rather than being copied into component-local registries. A change to
ownership, naming, or theme mapping must update this guide in the same PR.

`text-link` and `text-link-hover` carry the hyperlink colors for first-party
body copy. They track what Markdown links already render, so a link a user
typed and a link an Agent wrote read the same: colored with no underline, then
underlined and a shade deeper on hover. Dark sits four lightness points above
the Markdown value because that stop was tuned against the canvas and reads
4.02:1 on the user bubble, while 74% is the first to clear 4.5:1. Markdown
keeps its own rule in the App stylesheet; these tokens govern first-party
markup.

Large editable surfaces use `border-surface-focus` to emphasize their existing
border on focus: neutral gray in light themes and muted amber in dark themes.
Keep the border width constant across interaction states. A shadow-only focus
overlay may fade through opacity, but must not duplicate the surface border or
depend on a negative inset to align its edge. The chat composer uses the default
`border` width for its surface and connector circles; intentional badge overlap
remains independent of border geometry. `data-slot="chat-composer-card"`
identifies the editable card for keyboard positioning and page tests.

The composer's focus overlay is `--okou-composer-focus-veil`. It is a runtime
theme value, so it is owned at `:root`: `signals/theme.ts` writes the theme
attributes onto the document element, and document scope keeps the token
available to any surface that needs it, including portaled ones. Light carries a
neutral veil, dark carries none, and the gradient themes tint it with the
canonical state layer. Each override keys off `[data-theme="dark"]` and
`[data-gradient-color-themes]` alone and wraps the theme test in `:where()`, so
it stays at the specificity of the rule it refines and source order decides
between them. Do not reach for the paired `.dark` class here: a class in the
selector is a first-party class-selector declaration, and the policy fails any
that the allowlist does not name. The two document-level theme selectors that do
spell it
are `global-environment` entries in `turbo/style-allowlist.json`, not a
precedent for a new rule.

A focus overlay is also sized to the space its surface actually has. The
composer sits 16px above the workspace pane's bottom edge, so the veil's offset
and blur must bring its falloff back to the surface inside that gap. An overlay
still painting when it meets a clipping ancestor or the pane edge ends in a
visible straight seam instead of fading out, and the gap is not a place to
absorb an arbitrarily wide shadow.

Standalone selectable controls use the shared `ToggleButton` and its required
`selected` prop. Its default `inline` layout keeps compact icon/text choices;
`layout="tile"` fills a grid cell with centered text and 12px horizontal / 10px
vertical padding for Agent profile Tone choices. It retains native button/ref
behavior and owns `aria-pressed`, the selected primary treatment, focus ring,
and disabled appearance. The shared `control-surface` and `control-border`
colors map to the runtime gray-50 and gray-400 ramps in both light and dark
themes, including palette overrides. `bg-state-hover-overlay` layers the
existing hover state over an opaque fill. The toggle variant keeps this
overlay's unconditional `:hover` behavior for touch compatibility; it preserves
the existing media-aware text hover utility.

`Button` represents an action; `ToggleButton` represents a persistent pressed
state. Both render through the internal `ButtonBase` in `button-base.tsx`, which
owns the Base UI button primitive, ref forwarding, render composition,
native-title handling and optional tooltip. Their typography, radius and focus
styles also share one base definition. Dimensions, icon sizing, transitions and
disabled appearance remain owned by each styled control. `ToggleButton` keeps
the native button and `onClick` contract; it does not manage state or change
group keyboard behavior.

Use `Toggle` inside `ToggleGroup` for filters and multi-select controls whose
arrow keys move focus without selecting. These are thin Base UI wrappers:
`ToggleGroup` retains array `value`/`onValueChange`, `multiple`, and event details;
`Toggle` retains `pressed`/`onPressedChange` and the group composition contract.
The group owns roving focus; Tab enters/leaves the group and Enter/Space activates
the focused item. The `filter`, `quiet`, and `primary` variants preserve compact
filter pills, quiet toolbar choices, and filled schedule choices respectively.
They share button typography/focus and reuse `buttonVariants` for button-shaped
choices. Filter rings are inset so horizontal scroll clipping cannot hide focus.
`ToggleButton` remains the compatible standalone `selected`/`onClick` control;
do not place it inside a `ToggleGroup` as a substitute for `Toggle`.

Business callers that require one selection reject an empty array while keeping
their controlled value, including an explicit All value. The generic group must
still permit empty selections. Permission Allow/Deny controls are explicit
commands and retain `Button` activation, including reapplying the current policy;
`ask` and `mixed` do not imply Deny. Use `SegmentControl` for radio groups whose
selection should follow arrow-key focus.

Both buttons keep `showTooltip` off by default. Turn it on only where a hover hint
helps, such as an icon control in a standalone toolbar. Leave it off for controls
repeated in a list: each one mounts its own tooltip trigger, which slows tests and
wastes user CPU. Every icon control needs an `aria-label` either way; with the
tooltip on, the label also supplies its content. Native `title` is always removed:
browser tooltips must not be used in application controls. The shared tooltip
supports disabled triggers and preserves full-width tile layout. Visible labels
and essential explanations remain available without hovering. Use accessible names
for icon controls and visible help or `aria-describedby` / `aria-description` for
input requirements. Preserve document titles and iframe accessible names;
component props named `title` that render ordinary text are unaffected.

## Component contracts

`PopoverContent` and `SelectContent` express their two-part shadow as an exact
arbitrary utility. It is not Tailwind's `shadow-lg`: the second shadow uses 5%
black. Callers can replace it through `className` (`shadow-none` for a bare
positioning box), and focus rings compose with the default shadow. Popup
`style` objects and Base UI state callbacks pass through unchanged and retain
their inline precedence. `TooltipContent` likewise keeps the `--tooltip-bg`
fallback and `--on-filled` foreground in overridable utilities. The switch
thumb uses literal white, because the shared `white` token changes with theme.

A component owns its own utilities. Reach for the component rather than
restating its treatment. Call sites own layout and container-query context;
app-wide stacking belongs to the shell, and floating-layer stacking belongs to
the shared primitives. Follow [stacking ownership](#stacking-ownership) for
any local overlap rather than adding a z-index to a control.

### Independently styled embedded components

A general-purpose embedded library owns its controls, accessible interactions,
public theme contract and standalone defaults. The App's integration adapter
maps that contract to shared semantic tokens and owns the resulting contrast.
Keep App palette names and values in the host; do not add an Okou dependency or
preset to the generic library. Streamed or embedded remote content retains its
own appearance.

Use documented component props and CSS variables rather than private selectors.
Map surfaces, foregrounds, diagnostics, hover/selection/focus, filled-action
states and elevation by semantic role. Reuse shared disabled/loading conventions.
A filled action's hover must retain its fill and readable foreground; a
translucent neutral wash alone replaces that fill. An overlay whose contrast
depends on the host surface must cover the unpredictable remote pixels beneath
it with that surface.

Keep mappings as live semantic references. Light/dark selection does not infer
the App palette, and palette changes can happen independently of it. Avoid
one-time computed-color snapshots and theme-keyed remounts. A theme change must
repaint an open popup while preserving the connection and input focus. Verify
computed paint and contrast with the compiled App stylesheet across light/dark
and available palettes; a DOM-only page test cannot establish those colors.
Retain independent library defaults for consumers outside the themed adapter.

The viewer's [theme ownership guide](https://github.com/okou-ai/cdp-viewer/blob/main/docs/theme-design.md)
defines its generic integration boundary; its API documentation owns the public
variable inventory rather than a second list here.

### The composer card surface

`Card` from `@okouai/ui` takes `surface="composer"` for the composer card and
the two surfaces that sit in its place: the service-status notice and the shared
thread's claim prompt. The variant carries the fill, radius, border, shadow, the
focus border transition and the `after` veil layer; callers keep layout,
including `@container/composer` on the group around the card. The shell owns
the composer's order relative to the transcript and app-wide layers; the card's
internal paint layers follow the local-isolation rule below. An existing
call-site `z-10` is not part of the surface contract or a pattern to copy.

### Composer attachments

The attachment components in `@okouai/ui` draw everything a message carries
before it is sent. Callers supply names, images, icons and translated labels;
they add no size, radius, inset or color.

| Showing                                 | Component                                            |
| --------------------------------------- | ---------------------------------------------------- |
| The row along the top of the composer   | `AttachmentRow`                                      |
| A picture or a video                    | `AttachmentTile` holding `AttachmentMedia`           |
| Any other file                          | `AttachmentTile` holding `AttachmentFile`            |
| An upload that failed and can run again | `AttachmentTile` holding `AttachmentRetry`           |
| A file that can no longer be read       | `AttachmentTile` holding `AttachmentError`           |
| A voice draft, or a quote from the chat | `AttachmentPill`                                     |
| Taking any of them off the message      | `AttachmentRemove`, with `on` naming what it sits on |

- **Inset and radius are one decision.** The row sits 8px from the card on the
  top and sides, with 8px between items, so a tile's radius is the card's 24px
  less 8. In a surface with `rounded-surface-compact`, pass `compact` to the row
  and every tile inside follows. Change the inset and the radius together.
- **The text keeps its own inset.** `--composer-content-inset` positions the
  message only; attachments do not read it.
- **The row never wraps.** More items scroll sideways under the shared
  `ScrollBar`, and an item added to a full row scrolls into view, so the
  composer has one height for any count. The host needs its own stacking
  context, because the bar sits above what follows the row.
- **Size follows what identifies the item.** A picture is recognized by its
  content and takes an 80px square. A file is recognized by its name and keeps
  that name through upload and failure. A quote refers to something already in
  the chat, so it stays a 32px pill and never looks like an upload.
- **Remove is always visible.** Touch has no hover to reveal it.

### The composer's width

Every width-dependent utility inside the composer reads the composer, never the
viewport. A chat panel beside the Cloud Browser is about 550px wide inside a
1600px window, so a viewport breakpoint there keeps the full-width layout in a
box that cannot hold it, and controls that belong to the same row stop
expanding at different widths. Controls size against one rule,
`composer-wide` — `@container composer (width >= 600px)`.

Keep the active task on the same row as Send. The space between the project
and trailing actions is a nested query container (`@container/task`). Image and
Presentation show inline options when both `composer-wide` and `task-wide`
apply. In tighter spaces, one task button opens the options, task switcher
and removal action. The menu uses a drawer on phones and a popover in narrow
desktop panels.

`@container/composer` sits on the group around the card, not on the card, so
the surfaces rendered beside it at the same width — the model-scope notice, the
pending-items strip — are inside it. Content portalled out of that subtree, such
as the template picker dialog and the model picker popover, is a different box
sized against the window and keeps viewport breakpoints.

It is a `cva` variant on the component rather than an exported class string,
because a class constant is not a component API: a caller can reorder it against
its own utilities, and nothing types which surfaces may take it. `surface`
defaults to `default`, so an unannotated `Card` is unchanged. The variant reads
the App's `--okou-card-shadow` and `--okou-composer-focus-veil` from the shared
package, the way `DialogContent` reads `--okou-viewport-height`.

### Page surfaces

`surfaceVariants` from `@okouai/ui` owns the shared page-surface treatment. Use
it on the existing native element, or pass its classes to `Card`; it does not
add a wrapper or change button, form, link, scroll, or overflow semantics. Its
`className` option composes layout utilities. `radius` is `standard` by default
or `compact`; `interactive` opts a whole surface into the pointer hover overlay
and defaults to `false`. A surface containing separate interactive children can
keep the default treatment.

| Decision        | Shared token / utility                                    | Theme contract                                                                                       |
| --------------- | --------------------------------------------------------- | ---------------------------------------------------------------------------------------------------- |
| Fill            | `bg-card`                                                 | Existing semantic card fill in each theme                                                            |
| Border          | `--color-surface-border`, `--border-width-surface`        | Gray 400 at the shared `--default-border-width` hairline; the browser rounds for its device scale    |
| Radius          | `rounded-surface`, `rounded-surface-compact`              | 1.25rem and a fixed 12px respectively in every theme                                                 |
| Elevation       | `shadow-surface` via `--surface-shadow`                   | Neutral lift in Light/Dark; the gradient theme uses the canonical state-layer hue with reduced alpha |
| Pointer overlay | `bg-state-hover-overlay`                                  | The shared interaction-state overlay painted above the opaque card fill                              |
| Transition      | `transition-[background-color] duration-150 ease-surface` | Background color only, 150ms, CSS `ease`                                                             |

The variant uses `border-(length:--border-width-surface)` so class merging
recognizes the border width independently of its color. Shared `cn()` registers
the custom radius and shadow scales with `tailwind-merge`, keeping composition
with existing UI primitives consistent with Tailwind generation. Register new
named scales there when the class merger cannot otherwise identify their
property group.

The pointer overlay reuses the shared `bg-state-hover-overlay` token rather than
declaring a surface-specific one, so one interaction-state decision keeps one
owner. Like the choice variant, it applies through `[&:hover]` to preserve the
existing touch-browser hover contract as well as pointer hover, and it does not
replace the card fill with a translucent background. Radius, border, shadow, and
transition decisions belong to this variant; use layout utilities for padding,
size, alignment, and overflow.

Integration and connector tests scope controls through the documented
`data-slot="integration-card"`, `data-slot="connector-card"`,
`data-slot="badge"`, and `data-slot="sidebar-thread-title"` component
boundaries. These slots carry no styles; tests must not locate surfaces through
class names.

The `--okou-card-*` variables are read directly by page-level surfaces — the
queue drawer's cards, the mail draft card, the onboarding pickers, and the
composer variant. They are not a supported API for a new surface; reach for
`surfaceVariants` instead. The chat transcript card reads its own
`--okou-chat-card-*` siblings.

### Grouped lists

A page of settings, accounts or devices is a stack of `ListGroup`s from
`@okouai/ui`. A group is a heading on the page and one `surfaceVariants` surface
that holds every row, so the text column keeps its 20px inset from one group and
one page to the next. `ListRow` puts what the row is on the left and its control
on the right.

- Controls in a row are 32px tall: `Button`, `Input` and `SelectTrigger` with
  `size="sm"`, icon actions with `size="icon-sm"`, and `Switch size="compact"`.
- `below` moves a wide control under the text on a narrow frame, and `extra`
  spans the row. The surface is a size container, so a control that adapts reads
  `@md/list-group:` rather than the viewport.
- An icon or `media` marks a row that stands for a thing, such as a device or an
  account. A setting carries neither.
- Use `ListGroupHeading` above a surface that is a `Table` or a set of cards, and
  pass `level={2}` where the group comes straight after the page title.
- `marker` holds a layer that marks the row, such as the tint that shows where a
  search landed. A marked row can take focus from the command that marked it.

### Sliding selection

Where one item of a control is chosen, the selection may slide to the next item
instead of cutting across. `TabsList` and `SegmentControl` do it with
`indicator`. Another single-choice control composes `SelectionIndicator` inside a
box with `selectionScopeClassName`, and gives the chosen item
`selectionAnchorVariants()` beside its own fill. CSS anchor positioning places
the indicator, so nothing is measured; a browser without it shows that fill.

### Tab levels and search fields

A page whose first line switches what the page is uses `TabsList
variant="title"`: each label is set as the page's title, the active one in full
ink and the rest receding, with no icon, rule, or fill, so selection changes
only colour and never shifts the line. A line under it that only narrows the
content keeps `plain`; pass `indicator` when one selection layer should slide
between its tabs instead of filling each. The two levels never share a shape.

A search input is `SearchField`: the shared `Input`, a leading search glyph,
and a clear button that returns focus to the field. Do not compose a new search
box from `Input` and an icon. Where results answer the arrow keys while the
field keeps focus, use `Command`; `CommandInput clearLabel` adds the same clear
button.

### Menu and select rows

Every popup list draws one row height: 36px, the same figure `Button` ships as
its default size and `IconButton` ships as its square. `MENU_ROW_HEIGHT_CLASS`
in `components/ui/menu-row.ts` is its single owner — `min-h-9 py-1.5 text-sm` —
and `DropdownMenuItem`, `DropdownMenuSubTrigger`, `PopoverItem` and `SelectItem`
compose it. It
is a floor rather than a fixed height so a row whose label wraps or whose child
is taller than the line box grows instead of clipping, and a floor rather than
padding alone because padding expresses the height only in terms of the line
box: a caller passing `text-xs` would quietly draw a 32px row. A bespoke row
built on `Button` inherits the same 36px from `size="default"`; the model
picker's lists state it as `h-9` because each row is a fixed single line inside
a scroller.

Callers own the content, the icons and the horizontal rhythm — `px-*` and
`gap-*` stay adjustable, and a wide menu with avatars legitimately runs `px-3`.
Callers do not restate the height. `py-*` and `h-*` on one of those components
fork the row. `ccstate/menu-row-height` fails the build on those utilities;
`min-h-*` stays available to raise the floor for a deliberate touch target,
and the chat thread header's actions keep `min-h-11` on that basis.

A popover that cannot be a menu, because it also hosts a field, a scroller or
in-place steps, still draws menu rows: `PopoverItem`, `PopoverLabel` and
`PopoverSeparator` inside `PopoverContent` at `p-1`, not hand-rolled buttons.
`PopoverItem` paints keyboard focus with the hover fill, as a menu paints its
highlighted item, instead of the native outline.

Two-line rows are a different control, not a taller menu row. The model picker's
type rail and its current-model rows pair a label with a summary line and state
their own `h-11` and `h-12`; they sit outside this contract because they are not
single-line list rows.

Section headings inside dropdown and select menus use `DropdownMenuGroup` with
`DropdownMenuLabel` (or `SelectGroup` with `SelectLabel`), sharing the
`px-2 pb-1 pt-1.5 text-xs font-medium text-muted-foreground/80` rhythm rather
than hand-rolled `<div>` or `<p>` headers. Single-select menu lists use
`DropdownMenuRadioGroup` + `DropdownMenuRadioItem` +
`DropdownMenuRadioItemIndicator`, and multi-select lists use
`DropdownMenuCheckboxItem` + `DropdownMenuCheckboxItemIndicator`. Both
indicator primitives reserve a right-aligned `size-4 shrink-0` column and
default to `<Check />` sized by the row's `[&_svg]:size-4` rule, so selection is
communicated by the trailing check without adding a persistent selected
background fill (`bg-state-selected` or `bg-muted`). Menu items rely on their
built-in `gap-2` (8px) between icon and label instead of per-icon `mr-*`
margins.

### Fills inside interactive rows

A fill drawn inside an element that takes a state — the icon tile in a menu
item, a command palette result or a hoverable list row — uses `bg-nested-fill`.
It is the state-layer colour at its own `--nested-fill-alpha` (6% light, 8.6%
dark), solved so a tile on the card weighs what `bg-muted` does at rest. Being a
layer, it stays one step off whatever is under it, including the row's hover
and highlight, and the palette presets carry it through `--state-layer`.

Do not reach for an opaque ramp stop there. The state ladder is solved to land
back on the ramp, so every opaque neutral coincides with some state: light hover
over a white card composites to `gray-100`, which is `--muted`, `--secondary`
and `--accent`, and sits within a hair of `gray-50`; dark hover over the card
lands on `gray-200`, which is dark `--muted`. The tile then reads as the row.

An image thumbnail in the same slot keeps its own fill behind `object-cover`;
the rule is for fills that are seen.

A `Kbd` keycap inside a neutral `Button` or other `bg-control-surface` control
takes `bg-state-pressed` instead. `nested-fill` is solved against the white
card, so on the `gray-50` control surface it is too faint to read as a key. The
pressed layer is still translucent, so the keycap keeps its step above the
control's hover and pressed overlays.

### Inline references

`inlineReferenceVariants` from `@okouai/ui` owns the shared treatment of
references in editable and rendered text. It supplies a 22px height with `my-px`
and `align-top` (24px total line-box height, so inserting a reference inside
`leading-6` composer or message prose never shifts line height or baseline),
`rounded-md`, the shared hairline with `border-state-pressed`, and
`bg-state-selected-hover` (`bg-state-selected` in dark). Both are translucent
state layers, so a reference sits one fixed step off whatever it is drawn on:
the composer card, the `bg-gray-200` user bubble, or the canvas behind an Agent
reply. Do not fill it from `--primary`: a palette's primary lightness runs from
23% to 78%, so a `primary/10` fill lands on the user bubble's own colour under
Cotton sky, and `bg-muted` resolves to that bubble's `gray-200` in every dark
theme. Labels use `text-foreground` to retain contrast on filled message
surfaces; reference glyphs use `text-selected-foreground` to follow the active
palette in light and dark. Callers keep their native editor, link, button, or
read-only span, the reference's icon or thumbnail, width constraints, and title
truncation.

Only interactive references opt into hover, pressed, and focus feedback. Editor
selection opts into a constant-width primary border and a stronger fill; focus
continues to own the ring. A reference with an inner action can omit outer
padding and let the action own its padding and feedback. Read-only references
retain the same resting surface without acquiring link or button behavior.

### Inline badges

`Badge` from `@okouai/ui` owns the shared inline badge and tag treatment: role
labels, status pills, version chips, and diagnostic key/value chips. It renders
a `span`; pass `render={<code />}` for another host element. It adds no wrapper
and takes no size or tone props.

| Decision    | Shared token / utility                        | Contract                                                                                  |
| ----------- | --------------------------------------------- | ----------------------------------------------------------------------------------------- |
| Fill        | `bg-gray-0`                                   | The neutral base of the gray scale in each theme                                          |
| Border      | `border`, `--color-surface-border`            | Gray 400 at the shared `--default-border-width` hairline                                  |
| Radius      | `rounded-md`                                  | One radius for every badge                                                                |
| Padding     | `px-2 py-0.5`                                 | One inset for every badge                                                                 |
| Line height | `leading-snug`                                | 1.375 of the badge's own font size, never an ancestor's                                   |
| Layout      | `inline-flex items-center gap-1 align-middle` | Icon and label share one row; `align-middle` applies where the badge is a real inline box |
| Icon        | `[&>svg]:size-3`                              | A direct child icon is 12px; call sites pass no size                                      |

The badge owns geometry and nothing else. Typography and foreground stay with
the caller, because a badge reads as secondary beside body text in one place and
as the value itself in another; pass `text-xs font-medium text-muted-foreground`
or let the badge inherit its context. Width constraints and flex behaviour
(`max-w-full`, `break-all`, `min-w-0`, `shrink-0`) also stay with the caller.

Tests scope badges through `data-slot="badge"`, which carries no styles. The
icon rule and that slot follow shadcn's badge, which this package's components
come from; the rest of shadcn's badge does not fit, because it bakes in
`text-xs font-medium` that the diagnostic chips inherit from their row instead,
and `whitespace-nowrap overflow-hidden` that would stop the long key/value chips
from wrapping.

Line height belongs to the badge because a font-size utility with an arbitrary
value carries no paired line height. A badge declaring only `text-[11px]` takes
its box from whatever `line-height` an ancestor happens to set, which varies by
tens of pixels across ancestors. It reuses the page-surface border tokens rather
than declaring badge-specific aliases, so one hairline decision keeps one owner.

Merge the badge's line height **after** caller classes. `tailwind-merge` removes
an earlier line-height utility when a later font-size utility appears: `text-xs`
replaces it with its paired line height, while `text-[10px]` leaves line height
inherited. The badge keeps `leading-snug` last so both named and arbitrary font
sizes retain the same unitless ratio. Callers choose the font size, not a
separate line height.

Control typography is a joint decision about font size, line height, height, and
padding. Keep that decision in the shared component; fixed-height buttons and
segments retain their own size scales. A line-height ratio is not a promise to
center every label's ink: capitals, descenders, and fallback fonts have
different extents. Verify stable baselines, descender clearance, icon alignment,
and long-label wrapping in a browser across representative Latin and Chinese
labels. Do not shift individual labels or impose a font-metric threshold on
every control to make one word look centered.

### Primary button colors

Primary actions use the shared `Button` default variant. Links styled as buttons
use `buttonVariants()`. Their fill, foreground, hover and pressed states follow
the selected color theme; do not override them with `bg-foreground`, `bg-black`,
dark neutral ramp stops, or literal near-black colors. Provider branding does
not exempt black fills. Monochrome marks inside buttons inherit the button's
foreground rather than assuming a white icon on a black fill.

`pnpm lint:style` rejects black fills on native buttons, shared button primitives,
button roles and links styled as buttons. The source check resolves constants,
imports, class factories and returned style helpers at their consumers. It also
checks state and viewport variants. Media backgrounds, artwork and translucent
overlays are separate surfaces and do not authorize a black action button.

### Round buttons

Buttons keep the shared 8px radius. Use `Button shape="round"` in two cases:

- **In the corner of a large-radius surface.** The button's radius plus its gap
  to the edge should equal the surface's radius. The composer card is 24px, so a
  32px round button sits 8px from it. Keep the same gap on every side; to align
  text with a borderless icon, move the text rather than the button, whose hover
  fill shows any uneven gap.
- **Floating over content,** such as carousel and image arrows.

New round buttons use `shape`, not `rounded-full` through `className`. Do not use a
round button in page, dialog, form or list actions.

### Neutral button and select variants

Use `Button variant="neutral"` for neutral actions and
`SelectTrigger variant="neutral"` for neutral select controls. Each component
owns its utilities. Style navigation with a native anchor or Router `Link` and
`buttonVariants({ variant: "neutral" })`; compose dialog actions with
`DialogTrigger render={<Button variant="neutral" />}`. The final element owns
its interaction contract; `neutral` is only a visual variant.

The components compose
`border border-control-border bg-control-surface text-foreground [&:hover]:bg-state-hover-overlay`
internally. Language, timezone, and voice-input settings all use the select
variant. Dimensions, padding, and radius remain with the existing component and
caller.

State both interactions as overlays above the surface
(`[&:hover]:bg-state-hover-overlay [&:active]:bg-state-pressed-overlay`), not as
replacement fills. `hover:bg-state-hover` and `active:bg-state-pressed` set
`background-color`, so they replace `bg-control-surface` rather than sitting on
it: `gray-50` is a warm stop (hue 15°, saturation 40%) and the state layer is
neutral, so a replacing fill drops the warm cast the resting fill carries, while
an overlay stays in the same family.

`text-foreground` is stated explicitly even where every current consumer already
inherits it, so a control moved onto a differently colored surface keeps this
treatment.

Preserve consumer-specific interaction colors when extracting shared styles. The
official workflow Configure button, for example, retains its existing
`hover:bg-primary-hover active:bg-primary-pressed` overrides.

### UI interaction contracts

Keep keyboard navigation, selection, focus and dismissal with the owning
control. Use form submission for forms and Tiptap or ProseMirror hooks for
editor input. Scope shortcuts to their intended context.

Register app-wide commands by action in `setupGlobalShortcut`. Declare editable
defaults in `installedShortcutDefaults` and include them in Keyboard settings.
Use `fixedShortcuts` or `numberedShortcutModifiers` for reserved actions and
keep the preferences validator aware of their bindings. Resolve help and hints
from the same definitions. Keep control-local keys with the control.

Preserve modifier-key navigation and native link behavior. Cancel an event
only where the action is owned. Explain changes to `preventDefault`,
`stopPropagation`, explicit blur or focus restoration in code or the PR.
Give intentional focus transfers a destination and preserve default focus
return on ordinary dismissal.

For menus and dialogs, compose the shared shadcn triggers and content so Base UI
handles opening, keyboard navigation and focus return. When focus must move to a
different control, use the primitive's `initialFocus` or `finalFocus` where
supported. Check that the destination still exists when the old surface closes.

### Semantic elements and Base UI composition

Choose the final DOM element before choosing the styling or primitive:

| Intent                             | Element and composition                                                                                                                                |
| ---------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------ |
| Action or toggle                   | Native `Button` / `ToggleButton`; keep the default `nativeButton={true}`.                                                                              |
| Button-styled navigation           | Native `<a>` or Router `Link` with `buttonVariants`; preserve destination, target, download, ref, and browser navigation behavior.                     |
| Input activation                   | Native `<label>` with `buttonVariants`; preserve `htmlFor` or the nested input association. Do not add button keyboard semantics to an ordinary label. |
| Trigger or close action            | `DialogTrigger`, `DialogClose`, `PopoverTrigger`, `PopoverClose`, `SheetTrigger`, `SheetClose`, or `DropdownMenuTrigger` with `render={<Button />}`.   |
| Intentional non-button action host | On primitives exposing `nativeButton`, set it to `false` when rendering a non-button element; the primitive still supplies button semantics.           |
| Tooltip target                     | `TooltipTrigger render={...}` with the actual target. Tooltip has no `nativeButton` prop.                                                              |

Base UI Button enforces button semantics even with `nativeButton={false}`.
Do not render a semantic link through it. `Button variant="link"` remains a
button action with link-like styling; navigation uses an anchor or Router Link.
Use `cn()` when combining variants with extra utilities so caller geometry keeps
its existing precedence:

```tsx
<Link
  pathname={ROUTES.workflows}
  className={cn(buttonVariants({ variant: "neutral", size: "sm" }), "h-9")}
>
  Browse workflows
</Link>
```

Compose multiple primitives through nested `render` props, with one final
interactive DOM element. Keep primitive-owned behavior on the primitive and
element-specific props on the rendered element. A custom render target must
forward its ref and spread all received props onto that same element. Do not
add a wrapper or manually clone/merge handlers to simulate the removed legacy
composition API.

```tsx
<Dialog>
  <Tooltip>
    <TooltipTrigger
      render={<DialogTrigger render={<Button variant="neutral" />} />}
    >
      Add automation
    </TooltipTrigger>
    <TooltipContent>Choose an automation</TooltipContent>
  </Tooltip>
  <DialogContent>{/* Dialog title and content */}</DialogContent>
</Dialog>
```

Preserve disabled/loading state, accessible names and relationships, composed
refs, single activation, popup open/close order, and focus restoration. A
non-button tooltip target keeps its original semantics and focusability.
Existing full-card buttons keep their hit area. Shared Dialog viewport,
safe-area, and portal ownership remain at the shared component boundary.

The project uses shadcn `base-vega`. Check the
[locked Base UI version](../../turbo/pnpm-lock.yaml) and the primitive's public
types before adopting a newer documentation example. See
[Base UI composition](https://base-ui.com/react/handbook/composition),
[Button semantics](https://base-ui.com/react/components/button#rendering-links-as-buttons),
and [shadcn links](https://ui.shadcn.com/docs/components/base/button#as-link).

### Cursor

The cursor follows the final DOM element, not the click handler. A pointer
means "this goes somewhere"; actions and controls keep the arrow, as they do in
native apps and in Tailwind v4's preflight.

| Final element                                                                                                                                                        | Cursor                                                                |
| -------------------------------------------------------------------------------------------------------------------------------------------------------------------- | --------------------------------------------------------------------- |
| Anchor or Router `Link` with a destination                                                                                                                           | The browser's pointer, drawn natively. Add nothing.                   |
| `Button`, a native `<button>`, Base UI `Toggle`, or a trigger rendered as a button                                                                                   | The default arrow, drawn natively. Add nothing.                       |
| A non-native control host: `<summary>`, a row `<label>` around a control, an option or menu row, a clickable table row, the span-based `Switch`, `Checkbox`, `Radio` | `cursor-default`, so text inside the control does not show the I-beam |

`cursor-pointer` and `cursor: pointer` are therefore never needed: the pointer
belongs to links, and links already draw it. The style lint rejects both in
Platform and UI source. Something that seems to need the pointer is navigation
and should be an anchor or `Link` with its destination. Cursors that describe a
specific affordance, such as `cursor-not-allowed`, `cursor-grab`, resize
cursors and `cursor-zoom-in`, are outside this rule.

An anchor carries a real destination where it is written.
`ccstate/require-anchor-href` rejects an `<a>` without `href`, with an empty,
`#`, `javascript:`, `vbscript:` or `data:` href, or with `role="button"`. An anchor whose plain click
performs something other than navigation, such as copying its URL, is a button.
Client-side routing and in-app previews remain links when modified clicks keep
the real destination. The PDF download link, whose object URL is attached in
its ref callback so the URL lives exactly as long as the anchor, is the one
configured exemption.

### Chat scrollbars

Compose `ScrollArea.Root`, `ScrollArea.Viewport`, `ScrollArea.Content`, and
`ScrollBar` from `@okouai/ui`. `ScrollArea.Root` paints the 2px inset focus
ring on an `::after` overlay above the viewport whenever a focus-ring-enabled,
tabbable viewport matches `:focus-visible`. Painting on the root rather than
using a negative `outline-offset` on the scrolling viewport keeps WebKit's
composited scroll contents (WebKit bug 227061) and viewport edge masks from
covering or clipping the ring.

Decide whether the viewport is a focus target before deciding its ring; never
change `tabIndex` only to hide or show the ring. Any `tabindex`, including
`-1`, lets a pointer press focus the viewport, so `-1` keeps focus there
without an indicator:

- **Interactive lists** (sidebar chat list, artifact category tabs, model
  panel, capability tray, Get Started pickers, template filmstrip and theme
  list): pass `focusable={false}`. The viewport has no `tabindex` and no focus
  ring; keyboard users move and scroll through the items, and a pointer press
  on empty space leaves the viewport unfocused.
- **Non-interactive overflowing content** (Markdown tables and fenced code
  blocks): pass `focusable="native"`. The viewport omits `tabindex` so pointer
  clicks and text selection never focus it, while browsers with native
  keyboard-focusable scrollers (Chrome 132+, Firefox) still allow Tab focus and
  show the root's overlay ring.
- **Programmatic full-pane scrollers** (chat transcript, `PageScrollArea`):
  keep `tabIndex={-1}` with no container focus ring.

The vertical track is 10px wide with 1px padding, a transparent left
border, and a flexible rounded `bg-border` thumb. Base UI hides it when content
does not overflow.

Visibility follows [Base UI's official Tailwind example](https://github.com/mui/base-ui/blob/v1.7.0/docs/src/app/%28docs%29/react/components/scroll-area/demos/hero/tailwind/index.tsx):
idle scrollbars are transparent and ignore pointer events; `data-hovering` or
`data-scrolling` makes them visible and interactive. `transition-opacity` fades
them out, while `data-scrolling:duration-0` reveals them immediately on scroll.
Base UI owns the interaction state and scroll timeout; the shared component
owns these visibility utilities alongside the shadcn geometry and colors.

Callers retain their viewport refs, scroll handlers, content layout, and
scroll-position ownership; they do not add scrollbar width, color, or offset
overrides. The documented `scroll-area-viewport`, `scroll-area-scrollbar`, and
`scroll-area-thumb` slots identify the shared parts for browser verification.

Markdown code blocks and tables scroll sideways through
`MarkdownHorizontalScroll`, which composes the same parts with a horizontal
`ScrollBar`. A native `overflow-x: auto` block would grow by its scrollbar's
thickness when a line starts to overflow wherever the OS shows scroll bars
permanently; the overlaid scrollbar keeps the block's height independent of
its overflow. Inside a `pre`, which admits phrasing content only, its
`phrasing` option renders every part, the bar and its thumb as block-level
`span`s. Its root clips to the caller's radius, because the bar is placed
against the root's box rather than inside the rounded viewport.

### Action icons

Choose the target with `size` and the glyph with `iconSize` on a quiet
`Button`. A child SVG's numeric size can lose to the button's CSS. Check the
rendered box, including the clickable area, in a browser.

| Use                                  | Glyph | Desktop target           | Shared control                                           |
| ------------------------------------ | ----- | ------------------------ | -------------------------------------------------------- |
| Composer dropdown indicator          | 12px  | Part of the 32px trigger | `DropdownChevron` or `<SelectTrigger compactIcon />`     |
| Clear search, reply actions          | 16px  | 28 × 28px                | `SearchField` or `size="icon-xs"`                        |
| Computer row, panel actions          | 16px  | 32 × 32px                | `PanelAction` or `size="icon-sm"`                        |
| Chat and file headers, sidebar menus | 18px  | 32 × 32px                | `ChatHeaderIconButton` or `size="icon-sm" iconSize="md"` |
| Existing large standalone actions    | 20px  | 36 × 36px                | `size="icon" iconSize="lg"`                              |

```tsx
<Button variant="quiet" size="icon-sm" iconSize="md" aria-label={downloadLabel}>
  <Download />
</Button>
```

- Keep leading glyphs and regular form select arrows at 16px. Allow 6px
  between a compact trigger's parts. Use the shared 36px search input and
  return focus to it when clearing.
- Center glyphs, use the default 8px radius and leave 4px between independent
  actions. Keep compact navigation spacing. Reserve 44 × 44px per independent
  touch action, allowing the row to grow or wrap without overlapping targets.
- Inherit `currentColor` and the shared 1.5 stroke. Quiet controls move from
  muted to foreground on hover. Keep the focus ring, pressed background,
  open or selected state and 50% disabled opacity on the whole button.
  Preserve meaningful status colors, rating fills, destructive actions,
  progress graphics and brand marks.
- `ccstate/icon-button-style` checks direct Lucide icons in standard quiet
  buttons, including Base UI triggers, panel actions and chat headers.
  Remove local glyph sizing, stroke, ink and opacity overrides. For a new
  size, update the shared control and this table together.

### Workspace sidebar

Use the [sidebar surface](../../turbo/apps/platform/src/views/okou-page/sidebar-surface.ts)
for horizontal alignment, just as the transcript shares its response column.
Measure from the sidebar's inside edge. The dimensions below assume a 16px root.

- On desktop the sidebar and the conversation are two sheets on
  `bg-workspace-ground`. One 8px step separates each sheet from the window, the
  sheets from each other, the list from the account footer and the list's edge
  from its rows. Change `--sidebar-inset` in `WORKSPACE_SIDEBAR_CLASS` with the
  outer margins, never one side alone. Draw the list's outline on a
  pseudo-element so its hairline adds nothing to that step. The Mac app clips its
  own window, so there the conversation stays edge to edge and only the list is a
  sheet.
- The section owns the inset on each side: 8px in the sheet, 12px elsewhere.
  Align row fills, the search field and the outside edges of the toolbar
  controls to it.
- A row with a leading icon reserves 32px. Center the glyph 16px into the row
  and start the label at 32px. Give a 24px avatar or thumbnail 4px on each side
  in the same space. Plain thread titles keep their text inset when no icon is
  present.
- Use [SidebarList and SidebarSection](../../turbo/apps/platform/src/views/okou-page/sidebar-list.tsx)
  for chat navigation. Leave 4px between adjacent rows, including between an
  expanded heading and its first row. Use SidebarRow for links. The virtual
  list already reserves 36px per 32px row, so keep the gap out of its contents.
- Directory rows (connectors, devices, artifacts) are two lines in 48px: a name
  over one line of detail, beside a 32px tile that spans both. Use
  [DirectoryRow](../../turbo/apps/platform/src/views/okou-page/workspace-directory-row.tsx)
  for all of them, so the height and the text start at 48px survive a switch.
  Put what needs attention first in the detail line. Hide row actions until the
  row is hovered or one of them has focus, and give the text their space.
- Cut text where it carries the least. Keep the end of a file name and the domain
  of an email, and start a URL at its host. Whatever the detail line cuts or
  counts appears in full on the row's details card and in its accessible
  description.
- Share the search icon slot, text inset and shortcut alignment between the
  dialog trigger and the directory input. A focus ring must leave the text in place.
- Align the collapse control and first switch on the icon column where the
  window controls allow. Keep the last action against the right inset.
- The selected switch is a folder tab cut from the sheet it opens: same fill,
  same outline, no line between them. Slide that one tab as the labels expand
  and collapse, on the capability tray's curve. Over the first switch it
  continues the sheet's left edge, so the sheet drops that corner. Skills has no
  switch, so no tab is drawn.
  Keep the selected button's 32px icon slot even when the label needs an
  ellipsis. End the label 8px plus the switch's own lead from the tab's edge, so
  it clears that edge by as much as the icon clears the other. Derive it from
  the lead rather than a fixed padding, because the lead tightens with the gaps.
  Use the quiet button's hover and press states for the other switches.
- After a switch the new list fades in from the side the tab moved to. The
  search row stays in place. A link, a reopened sidebar and reduced motion show
  the list without movement.
- On desktop, use the toolbar **content** width. Halve the gaps between the
  switches below 292px and close them below 272px, so the open tab keeps its
  whole English label at the default width. Below `@3xs` keep the filter visible
  and use the header creation menu for devices and connectors. Mobile
  directories keep separate 44px actions next to the search input.
- Anchor the account footer to the bottom of the sidebar during loading,
  empty and error states as well as when the list fills its scroll area.

Verify every section at the minimum sidebar width and on either side of
each container breakpoint. Compare icon centers, text starts and shortcut
positions, including when the search control changes roles.

### Icon controls and dialog bodies

`IconButton` from `@okouai/ui` owns a neutral 36px square control, the shared
radius, muted hover fill, and keyboard focus ring. Its `aria-label` is required;
callers provide the icon, foreground, opacity, and positioning. It reuses
`ButtonBase` for native button behavior, refs, render composition, and
optional tooltip support. Tooltip stays off by default. Use `Button` for action
variants; `IconButton` preserves the neutral dialog and sheet close treatment.
Compose it through `DialogClose` or `SheetClose` using `render` so Base UI keeps
ownership of closing and focus restoration, with one native button in the DOM.

`DialogBody` owns a native scrolling body and its thin scrollbar. It adds no
wrapper: layout, padding, and grid columns stay with the caller. Set
`scrollable={false}` when a child owns scrolling, as in the plan-selection grid
below a fixed header; the body keeps the same DOM element across step changes.
The existing `overflow-hidden` override used by artifact previews is retained.
The default `DialogContent` inner container also uses `DialogBody`, preserving
its `dialog-inner` slot and its protected vertical scrolling.

Scrollbar styling is private to `DialogBody`, not an exported class-name API.
The component owns a thin scrollbar with a neutral thumb on a transparent
track, through the standard `scrollbar-width` and `scrollbar-color` properties
only: an element that sets either has its `::-webkit-scrollbar` rules ignored
in Chrome 121+ and Safari 18.2+, so WebKit pseudo-element utilities beside them
would be dead. All default dialog bodies use this treatment, including the
existing workflow-recommendation detail body; artifact previews retain their
own clipping and internal scroll ownership.

`IconTooltip` merges its disabled-child wrapper's utilities with `cn()`, and the
Mermaid diagram box passes its own `wrapperClassName` into that slot.

### Dialog viewport ownership

`DialogContent` owns the Base UI viewport and popup. Windowed dialogs are
centered inside the four safe-area insets plus a 24 px gutter. Fullscreen
dialogs paint to the viewport edges while their content and close control stay
inside the safe-area insets. The environment values come from the existing
`--sat`, `--sar`, `--sab`, `--sal`, and `--okou-viewport-height` properties; the
shared primitive also works with native `env()` insets outside Platform.

Callers select `maxWidth`, `smMaxWidth`, `height`, `position`, and `mode`.
`position="top"` anchors windowed search palettes below a responsive safe-area
inset instead of recentering them when results change height. Other dialogs
remain centered. Use `scrollable={false}` only when a constrained child owns
scrolling, keeping search controls outside that child's scrolling region.
The popup fills
the available safe width and is capped by `maxWidth` (default `lg`);
`smMaxWidth` changes that upper bound only from the shared `sm` breakpoint.
Width caps never set a fixed width or determine height. Preserve existing
breakpoints and units when migrating: `sm:max-w-[480px]` becomes
`smMaxWidth={480}`, and `max-w-[25rem]` becomes `maxWidth="25rem"`. The artifact
preview uses `maxWidth={1440} height={1000}`. Every variant is capped by the
available viewport, so increasing a cap cannot increase the safe boundary.

The popup does not accept `className`, `style`, or `render`. Use
`contentClassName` for the inner layout and `DialogBody` for a scrolling body
below a fixed header. `contentClassName` remains subject to the style policy.
By default, the shared inner container protects vertical scrolling even when
caller layout classes include `overflow-hidden`. Short panels must keep their footer actions
reachable by scrolling; clipping the popup to its safe boundary is not enough.
Use `showCloseButton` instead of CSS selectors that hide the close control.
`hideWhenNestedOpen` takes the popup out of view for as long as a dialog opened
from inside it is on top, reading Base UI's `data-nested-dialog-open` state on
the popup. Take it where the nested dialog is the same surface seen closer and
is narrower, so the uncovered edges would otherwise read as a second panel
behind it; both dialogs keep their own backdrop either way. Business code must
import the shared dialog rather than Base UI's dialog primitives; ESLint
enforces this boundary. Preserve Base UI's focus, nested portal, outside-press,
and animation-completion ownership when changing it.

Dialog spacing follows shadcn/ui v4. The inner container owns the outer
padding and the spacing between sections through `contentClassName` (`p-*`
and `gap-*`); a header, body or composer section does not pad itself, so two
sections never stack their insets. A section that runs edge to edge, such as a
tinted band or a command surface that owns its insets as in `CommandDialog`,
cancels the padding with matching negative margins. `DialogHeader` stacks its
children with flex `gap-2`; adjust it with `gap-*`, not `space-y-*`. Tailwind
v4 `space-y-*` adds a bottom margin to every child but the last, so a
visually hidden last description still leaves a gap under the title, and it
adds to the base `gap` rather than replacing it.

The windowed popup's radius is `rounded-2xl`, and a layer inset from one of its
edges derives its own from that figure: inner radius = 16px minus the inset it
keeps. A layer sitting 8px inside the dialog therefore takes `rounded-lg`. Two
equal radii separated by a gap are not
concentric: the inner arc turns too late, and the corner reads as a mistake
rather than as a nested surface. A layer that meets the edge with no inset
keeps the dialog's own radius.

The shared `Drawer` is a modal, swipe-down bottom surface built on Base UI's
Drawer. `DrawerContent` owns its portal, backdrop, dynamic viewport cap,
horizontal/bottom safe areas, swipe motion, and translated close control.
Keep a fixed `DrawerHeader` above a `min-h-0 flex-1` scrolling body, such as
`DialogBody`. Responsive forms can use `Dialog` on wide screens and `Drawer`
on narrow screens while sharing their content and ccstate owner. When a menu
hands off to either modal, keep the modal outside the closing menu subtree,
transfer resource ownership in one command, and restore focus to a surviving
control rather than the menu item that unmounted.

### Chat transcript cards

`ChatCard` in `turbo/apps/platform/src/views/okou-page/components/chat-card.tsx`
owns the surface shared by transcript notice cards, action cards and media
frames. It follows `Badge`'s `useRender` shape, so a caller picks the host
element with `render` and gets no wrapper. It is App-owned rather than shared,
because its radius and shadow read the App-only `--okou-chat-card-*` variables,
which the App stylesheet declares at `:root`.

The base `ChatCard` border keeps a whole pixel rather than the shared `border`
hairline. A fractional border visibly repaints when card contents resolve, so a
card would flicker at its edge as an image or an iframe lands; a whole pixel
does not. Its color uses `border-border/70`. The chat-card radius token resolves
to 16px, one step below the 20px page-card radius.

A card that asks for an answer uses `ChatActionCard` and `ChatActionCardBody`
from `chat-action-card.tsx`: permission, tool, Google, connector, account,
device, browser, wallet, bank, email and plan requests. The frame has 16px on every
side of a 40px header, with a 36px action row below it until the card is 640px
wide. Every state fits the same two lines, so the cards share one height at a
given width and an answer never moves the transcript:

- The title asks the question. The second line says for what, and for how much.
- Anything longer goes in `details`, which opens from the info mark that ends the
  second line, on hover or press.
- `error` takes the second line's place. It never adds a third.
- The answer, or what became of it, is the only thing on the right.
- The button is filled when pressing it grants or commits. It is `neutral` when
  it opens a review, a dialog or another site first.

Run-status notices are not requests and keep `ChatNoticeCard`.

Embedded cards own their typography. `MarkdownFrame` wraps the generated body
in a `display: contents` scope root marked `data-slot="markdown"`; the vendored
Markdown stylesheet and its theme adapter live in
`@scope ([data-slot="markdown"]) to ([data-markdown-ui])`. Tailwind inlines the
pinned vendor import inside that scope, before the adapter, without changing
the vendor artifact.
An action slot or media preview marks its UI root with `data-markdown-ui` and
ends the surrounding prose scope. A paragraph containing an embedded preview
keeps its own prose styling, including adjacent links and inline code.
A separate Markdown frame inside a card can still start its own scope. Theme
selectors read the frame's `data-color-mode` within that scope, rather than
depending on ancestors outside it. Keep normal theme/font inheritance;
do not reset every property on card descendants.

Each Markdown card slot is also a query container. Action layouts measure that
available width, including beside a sidebar, rather than the browser viewport.
Connector/account, permission, bank access and upgrade actions switch to their
compact horizontal frames at 640px. The browser input card retains its own
520px breakpoint and reserved heights. At a fixed width, loading and settled
states must keep the same mounted outer frame.

Mount the approval frame before the request type is known. Keep it through
any second read, including single and batch email reviews. The skeleton and
resolved content use the same icon, summary and action slots. A full-card
mail button fills the frame and inherits its radius. It owns hover, focus
and activation. The outer card owns the border, fill and shadow throughout.

`cn()` merges the base with the caller's `className`, so a conflicting base
utility is dropped rather than outranked and no layer ordering is involved. The
browser session card's hover and selected borders rely on this.

The radius and shadow use `rounded-[var(…)]` and `shadow-[var(…)]`, matching the
call sites that read the page-level `--okou-card-*` siblings the same way.
Tailwind's shadow utility composes `--tw-shadow`, so the serialized `box-shadow`
carries four fully transparent placeholders; the painted result is unaffected,
and a comparison should normalize them away rather than treat the string as the
contract. One consequence is that `tailwind-merge` cannot classify an arbitrary
`shadow-[var(…)]` as a box-shadow and so will not drop it for a caller's own
`shadow-*`. No consumer overrides the shadow today. Registering `@theme` tokens
and a named `shadow-*` scale in `cn()` would restore that, and is the documented
route if a consumer ever needs it.

Giving the artifact preview a card surface is a separate visual decision: its
container currently has no card treatment, and adopting the shared base there
would change its appearance substantially.

## Cross-cutting rules

These apply wherever the situation comes up, not only to the surface that first
met it.

### Floating layers and portal ownership

Read [UI layering](layering.md) for scenario choices, implementation links, and
behavioral checks.

Portals belong to the shared primitives. Business components must not import
`createPortal` from `react-dom`; `no-restricted-imports` in
`turbo/apps/platform/eslint.config.js` enforces that. `DialogContent`,
`SheetContent`, `PopoverContent`, `SelectContent`, `DropdownMenuContent` and
`TooltipContent` already own that relocation through Base UI's own `Portal`.
The primitives also own the focus, outside-press, scroll-lock and `aria`
behavior appropriate to each interaction pattern; relocation alone supplies
none of those behaviors.
The portal there is not a rendering convenience: it is what lets a layer escape
an ancestor's `overflow` clip or `transform` containing block, which is a DOM
constraint rather than a state-location one. The shared toaster deliberately
portals to `document.body` with its own priority above ordinary app dialogs.
That is the app's notification policy, not a universal ordering rule for toasts
or a way to outrank the browser's top layer.

Opening a popup must leave the trigger under the pointer through mouse release.
Keep local popup hosts out of the trigger row's layout. With `display: contents`,
the portal's own wrapper can become a flex or grid item even if the popup is
fixed. In a browser, press the trigger, hold the pointer still and release.
Check the hit target at both events and repeat in native fullscreen if supported.

An app-local surface renders in a stable host owned by the layout. An action
bar can use `sticky` to remain visible within its scrollport; sticky positioning
does not escape that scrollport's clipping or stacking context. A fullscreen
panel or cover needs a shell-owned host that can paint over every region it
covers. `fixed` changes positioning, but does not escape an ancestor's stacking
context. Establish the correct host before removing an existing portal.
Swapping a subtree between a portal and its written position remounts it, which
costs the scroll position and any DOM state it held.

Artifact list and preview fullscreen surfaces use the shared `FullscreenPanel`
primitive. The fullscreen surface participates in the isolated app root at
`z-40`, above workspace and sidebar content and below body-level Base UI dialogs
and menus. That ordering depends on the fullscreen host staying inside the app
root's stacking context. Business components do not own this portal or its
stacking utilities.

A shell-owned host outside the workspace boundary keeps the same portal
container in the same DOM location in both modes; only fullscreen geometry
changes. Keep navigation outside the mobile single-pane body, and keep the docked
sidebar's width reserved during fullscreen so covered chat content does not
reflow unnecessarily. The host's ancestors must
not introduce a stacking or containing-block boundary that traps the fixed
surface. A host that inherits a docked-only safe-area override must stop applying
that override while its surface covers the viewport.

Reflowing Markdown previews opt into `FullscreenPanel`'s `scrollAnchor` contract.
The primitive captures the first visible content block and its viewport offset
before React changes the fullscreen styles, then restores that reading position
after committing the fullscreen geometry. It temporarily disables native scroll
anchoring during the commit so browser compensation cannot compete with
restoration. Each toggle captures the current reading position, including
scrolling done in fullscreen.
Retaining a DOM node and its numeric `scrollTop` alone does not preserve a
document's reading position when its line wrapping changes.

An anchored surface's collision boundary is the one safe-area decision CSS
cannot reach, because Base UI's positioner is a JavaScript engine measuring
against the raw viewport. `PopoverContent`, `SelectContent`,
`DropdownMenuContent` and `TooltipContent` therefore default `collisionPadding`
to the insets plus a gap, read once inside `@okouai/ui`. A caller asking for a
larger gap widens that boundary per side rather than replacing it: a request for
more room is not a request for less protection, and replacing it would silently
strip the insets from the few surfaces that state a gap of their own.

Safe-area insets are the surface's own responsibility whenever it is `fixed`
and meets a viewport edge. `#root` carries the top and horizontal insets as
padding and delegates the bottom one, and a fixed box is laid out past that
padding box whether or not it was portalled, so "is it portalled" is the wrong
question and "is it fixed against an edge" is the right one.
[Page layouts](#page-layouts) registers the `p-safe` utility and the viewport
height tokens these surfaces take.

#### Stacking ownership

Business controls must not assign themselves priority over unrelated app
regions. Icon buttons, menu triggers, cards and other content leave that
relationship to the owning layout or primitive.
A row's background already paints behind its children; a button does not need
`relative z-10` to sit above it. Event propagation is handled by event handlers,
not by raising the button's paint order.

- Shared floating primitives own their portals inside `@okouai/ui`. Base UI
  appends top-level portals after the isolated app root and nests descendant
  portals under their owner. `DialogContent` and `SheetContent` give their portal
  host `relative z-50`, keeping the backdrop, popup, and descendant portals in
  one stacking context above page-level popovers, including those that mount
  later after data loads. Anchored surfaces keep their natural paint order;
  a menu opened inside a dialog remains inside that modal context and above
  its parent. Preserve this nesting rather than raising only the dialog popup
  or all popovers. Callers must not override this order with z-index. Changes
  require a demonstrated ordering failure and a browser regression test.
- The shell owns app-wide non-portal layers such as drawers, scrims and
  fullscreen panels. Keep a small fixed set of literal Tailwind z-index
  utilities in shell-owned files, below the shared floating layer in the
  stacking context where they compete. Document each layer's host, the context
  it participates in and the siblings it must cover.
- Necessary overlap _inside_ a component is a local exception. Keep all
  participating elements inside a deliberate local stacking context; use
  `isolate` when the host does not already provide that boundary, and document
  why their order is needed. Keep the z-index inside that host;
  it must not rank the component against the shell. Prefer ordinary paint order
  when it already produces the intended result.

Use literal utilities at those owning layers. Do not introduce a parallel
z-index token ladder or component-local `--layer-*` variables. This is the
project's ownership convention, not an industry-wide prohibition or a
limitation of CSS custom properties:
Tailwind can express a variable-backed z-index, but neither a variable nor a
larger literal lets a descendant escape its ancestor's stacking context.

Keep the app root's stacking boundary in both display modes. `position: fixed`
already establishes it in a browser tab. Standalone mode changes the root to
`position: absolute` for iOS editing, where `isolation: isolate` preserves that
boundary. Removing isolation because it is redundant in a browser tab would
let app layers compete with body-level portals in standalone mode.

Audit the context, not a numeric threshold. A positioned `z-0` creates a
stacking context just as `isolate` does; transforms and opacity below 1 can
also create one. Review those boundaries before adding isolation to a layout
wrapper, especially when descendants need to cover other app regions.

Static lint cannot prove the runtime ancestor chain or paint order. The routine
Playwright gate covers chat send-and-reply rather than layout or pointer hit
targets. Class names and computed z-index values alone cannot verify those
relationships.
Fullscreen state preservation also needs the shared primitive's state and
scroll regression coverage. Standalone behavior still needs installed-PWA
acceptance; desktop browser coverage does not establish iOS keyboard behavior.

### Horizontal hairline rules

The width of a horizontal rule joins the shared hairline — `border-t` reads
`--default-border-width` rather than naming a value — so these rules are not a
second registry for a decision that token already owns. Its color depends on
what it parts:

- Rows inside one surface, in a `ListGroup` or a `Table`, take
  `border-t-divider`. The surface already holds them together, so the rule only
  hints at the next row and stays two steps lighter than the outline around it.
  `ListRow` and `TableCell` draw it; a row with its own markup inside a
  `ListGroup` takes `listRowDividerClassName`.
- Sections of a menu, and regions of a frame such as a navigation column and the
  page beside it, take `border-t-gray-400` or `border-r-gray-400`, the color of
  the surface outline.

The shared `Select` and `DropdownMenu` separators compose these utilities
alongside their existing `border-0`. That paints because Tailwind emits
`border-width` before `border-top-width` inside the utilities layer. Tests
select both separators through `data-slot`.

### The all-round hairline

A four-sided hairline on a settings card, diagnostic panel, table or chip is
`border border-surface-border`. `--color-surface-border` is the registered name
for this decision — the page-surface and badge tables above point at it — so
these consumers take it rather than the raw `border-gray-400` ramp stop the
horizontal rules kept. `border-border` would be wrong here: `--border` is
`--gray-300`, one stop lighter.

### Top-edge clearance

A control that meets the top edge of the surface holding it clears that edge by
24px, and never by less than the vertical gap between the items below it.
`DialogContent` carries `p-6` and the shared `DetailPageHeader` carries `pt-6`,
so a page that composes its own header owes the same value rather than a smaller
one of its own. The edge is read against the group's own rhythm: a clearance
equal to the gap inside the group makes the first control read as cropped by the
edge instead of placed against it.

Controls that stay in place while a page scrolls stand above its scroll region,
so their clearance is the padding of the strip that holds them and does not
change with the scroll position. The connectors toolbar carries the 24px
itself. A header that hides its content at a breakpoint stops contributing
padding there, so below `md` the toolbar's own top padding owns the whole
clearance.

### Animated layers

`RunningIndicator` owns its Tailwind utilities directly in JSX. Reuse the
component through its props; its internal class strings are not an exported
styling API. Both animated layers set their resting offset through an arbitrary
`[transform:translate(-50%,-50%)_scale(...)]` rather than Tailwind's
`translate-*` and `scale-*` utilities.

That is not a style preference. Those utilities set the individual `translate`
and `scale` CSS properties, while the keyframes animate `transform`. The
individual properties compose with an animated `transform` instead of being
replaced by it, so the layer would carry the centring offset twice for the whole
cycle and visibly misplace the indicator at every phase.

Register a keyframe animation as an `--animate-*` theme entry so consumers reach
it through `animate-*` rather than an `animation` shorthand. Each
`RunningIndicator` layer aligns its animation start time to the document
timeline's zero on every `animationstart`, including CSS restarts after an
ancestor stops being `display: none`. This keeps separately mounted or revealed
indicators on one clock without a wall-clock sample or a timer.

The optional `phaseOffset` prop is the fraction of a cycle by which an indicator
trails phase zero; it defaults to zero for same-phase consumers. The component
normalizes it into a nonpositive fractional CSS delay, so even a large offset
starts animating immediately. Both layers use the registered
`--duration-running-indicator` token for their cycle and delay calculation.
Changing the prop updates the phase relative to the existing timeline origin,
not the mount or re-render time.

A `@media (prefers-reduced-motion: reduce)` override that resets a value back to
its initial belongs on `motion-safe:` on the rule it would override, rather than
as a second `motion-reduce:` utility. Both utilities land in the same layer at
the same specificity, so a `motion-reduce:` override would depend on Tailwind's
emission order to win; `motion-safe:` simply does not apply, and the registered
initial value is what reduced motion resolves to anyway.

### Literal colors and gradients

Tailwind's color and gradient utilities interpolate in oklab, so they do not
reproduce a literal `rgb()` fill or a plain `linear-gradient()`. Reach for the
ergonomic utilities when a token supplies the color, and for an exact arbitrary
value such as `bg-[rgb(255_255_255_/_0.18)]` or
`bg-[linear-gradient(to_top,#bdf9ff,#ffffff)]` when a specific value is part of
the design.

### Colors that stay fixed across themes

`white` and `black` are not fixed colors. They swap in Dark, so `text-white`
turns near-black on a fill that stays dark, and a `bg-black` scrim lightens the
image it should dim. Lint rejects both names in class strings. Choose the color
by its role:

- **Text and icons on a fixed dark or colored fill:** `text-on-filled`, which
  stays white. A lighter tint on such a fill is `bg-on-filled/15`.
- **A scrim, a media backdrop, or a gradient over media:** `bg-overlay`, usually
  with an opacity. It stays Ink.
- **A surface that must stay white,** such as the margin of a QR code or a
  document page: the literal `bg-[#ffffff]`.
- **A product surface that follows the theme:** `bg-card`, `text-foreground` and
  `border-foreground/10`.

Change a scrim and its label together. A fixed label on a scrim that still swaps
has no contrast in Dark.

### Ancestor state without the hover media query

Tailwind wraps `hover:` and `group-hover:` in `@media (hover: hover)`, so a
`group-hover:` utility is not equivalent to an ungated `.parent:hover .child`
rule: the ungated form also fires on coarse pointers, where a tap leaves a
sticky hover. Reproduce that contract with an arbitrary variant over the
containing semantic element, as in
`[:is(a:hover,a:focus-visible,button:hover,button:focus-visible)_&]:…`,
which generates the same unconditional descendant selector at the same
specificity, and folds a two-state rule into one utility. This matches the
unconditional `[&:hover]` form the choice and surface variants use; reach for
`group-hover:` only when the media gate is wanted. The sidebar copy foreground
is such a case: it keeps the guard deliberately, because a foreground that never
repaints on a sticky tap state is the better behaviour there, while a title that
never scrolls to its end would lose the affordance.

Spell such a variant out at every call site. Tailwind's scanner is text-based,
so a variant assembled from a constant produces a candidate that never appears
in the source and therefore generates no CSS at all.

The shared hover-scroll title keeps its `@property --okou-nav-title-progress`
registration in the App stylesheet. A registration is an at-rule rather than a
class selector; it lets the transition interpolate a number and inherit it into
the max-content text. Tailwind utilities derive the live distance and fade from
that text's width and its clipping container's `100cqw`. Semantic-control input
commands sample pacing before enabling `data-title-revealing`, so a style flush
cannot start the transition with an old duration. Both directions respect
reduced motion. `data-slot="sidebar-thread-title"` identifies the sidebar clipping
box for page tests; resource titles use `data-slot="hover-scroll-title"`.

WebKit renders that title static and truncated with an ellipsis instead.
[WebKit bug 325845](https://bugs.webkit.org/show_bug.cgi?id=325845) leaks every
computed `calc()` that still mixes a percentage with a length, once per style
resolution, and the reveal resolves five of them per title on every frame of
its transition. `titleRevealSupported$` owns the engine check and records when
to remove it.

### Product illustrations

Render a picture from the product set with `ProductIllustration`, by name. It
picks the file drawn for the current theme. A picture without a dark file is
printed on paper, so place it on `bg-illustration-canvas` or another surface
that keeps its value in both themes. A dialog that opens with a picture uses
`DialogIllustrationBand` and `DialogIllustrationClose`, which keep one height
and a close control that stays readable on the paper. Files live in
`okou-ai/static-files` under content-hashed names; register a new or redrawn
one in `src/lib/product-illustrations.ts`.

### Illustration strokes

`--border-width-illustration` (1px) and `--border-width-illustration-marker`
(1.5px) are App-layer tokens for artwork that is drawn rather than chrome. They
are a different decision from `--default-border-width`, not a competing value
for it, in the same way `border-2` is: the hairline decides how thick _a border_
is, while an illustration owns the weight of its own outlines. Both are
identical in Light and Dark, because a stroke weight is not a theme value.
Consumers read them through `border-(length:--border-width-illustration*)`
beside `border-solid`, the same shape `Card` uses for `--border-width-surface`.

Their scope is artwork, and nothing else. A control, surface, card, input,
divider or any other piece of product chrome takes the shared hairline; reach
for these only for a drawing whose strokes are part of the picture. They live in
the App token layer until multiple product surfaces need them, then promote to
`@okouai/ui`.
Adding a third weight is a token change, not a call-site decision.

A drawing that wants real white spells the literal `#ffffff`, because
[`white` follows the theme](#colors-that-stay-fixed-across-themes).

## Surface notes

Decisions that belong to one surface. Read the relevant note before changing
that surface; none of them generalizes on its own.

### Page layouts

Choose the existing layout that owns the page structure. Route setup selects
`pageLayout$`; the Router's `LayoutHost` supplies `SidebarLayout` or
`StandaloneLayout`, and the page supplies the content inside it.

| Component                                         | Use it for                                                                                  | Placement                                    |
| ------------------------------------------------- | ------------------------------------------------------------------------------------------- | -------------------------------------------- |
| `SidebarLayout`                                   | Workspace pages with navigation and a workspace pane                                        | Selected by the router's `sidebar` layout    |
| `StandaloneLayout`                                | Independent flows with shared theme and dialogs, such as authorization and browser sessions | Selected by the router's `standalone` layout |
| `OnboardingShell`                                 | Step-based onboarding with progress, account controls, and an optional footer               | The onboarding page's outer layout           |
| `PageShell` in `okou-page/connect-page-shell.tsx` | Connector sign-in, authorization, and status content in a centered card                     | The connection page's outer layout           |
| `ConnectorFlowCard`                               | Connector icons, status, and return actions on setup and result pages                       | Uses `PageShell` inside `StandaloneLayout`   |
| `DetailPageShell`                                 | A detail page's flex and scroll container                                                   | Content inside an existing workspace layout  |
| `PageScrollArea`                                  | The scroll region below a workspace page header that stays in place                         | Content inside an existing workspace layout  |

Pages rendered inside a shared layout reuse that layout's outer container.
Independent pages that already own their structure, such as `ExportPage`, keep
their native root element. A page does not restate the shell it renders inside.

For workspace side panels, `SplitPane` owns the width, resize handle, and
divider. Compose [Panel](../../turbo/packages/ui/src/components/ui/panel.tsx)
from `@okouai/ui` inside that slot. Use `FullscreenPanel` when the same content
can expand in place. It already renders `Panel` and preserves the mounted view.

- `--panel-header-height` in the shared stylesheet is the one height for
  headers that sit side by side: 56px, or 48px where the workspace sheet lines
  up with the Mac title bar. `PanelHeader` and the chat header read it. Change
  it on the sheet rather than setting a height on one pane, and derive a
  toolbar's side inset from it when its buttons need equal space on each side.
- In the desktop workspace, the panel owns its tabs and window controls. With two
  or more items open, `PanelTabRow` takes the shared header height and each
  tool's header becomes the shorter row below it. With one item there is no tab
  row. Give a tool `WorkspacePanelFullscreen` and `WorkspacePanelClose` so its
  window controls land in the panel's corner instead of its own header.
- Use `ThreadPanelHeader` for a standard title, count, and controls. Compose
  `PanelHeader` for other views. Put optional `PanelBack` or `PanelBackLink`
  first, then `PanelTitle`. Group a title and `PanelSubtitle` in `PanelHeading`.
  Use `render` to preserve a native landmark, heading level, or router link.
- Put content actions in `PanelActions`. Use `PanelAction` for an icon command
  and `PanelSeparator` between content and window actions. `PanelControls`
  orders the available split, fullscreen, open-window, and close controls.
  Pass destinations to `PanelOpenWindow` as links and native commands as
  callbacks. The owner decides what closing a panel does to a live session.
- Keep filters below the header and fixed actions in `PanelFooter`.
  `PanelBody` uses the shared `ScrollArea` for lists. Refs, scroll handlers and
  `className` target the viewport. Use `contentClassName` for inner layout and
  `focusable="native"` for non-interactive content that can overflow. Set
  `scrollable={false}` for static content or a child-owned viewport. Browser
  tabs and chat keep their specialized controls.

Viewport sizing stays on the existing native roots through
`box-border h-full max-h-full min-h-full overflow-hidden`. Page roots reserve
the bottom safe-area inset with `pb-(--sab)`; `SidebarLayout` uses `pb-0` so its
scrollports reach the viewport edge and its content/composer owns the inset.
Document sizing, top and horizontal insets, and PWA keyboard handling remain
owned by the existing global environment rules.

A page that covers the viewport is the exception. The browser session page is
`fixed inset-0`, so it is positioned against the viewport rather than inside
`#root` and inherits none of the insets that element applies; `#root` reserves
the top and horizontal insets for every route, but a fixed descendant is laid
out past them. That page therefore takes all four insets with `p-safe` and pins
its own height with `h-viewport max-h-viewport min-h-viewport`.

Viewport-covering authorization and action pages keep their card gutter with
the directional `*-safe-offset-*` padding utilities, rather than combining
`p-safe` with ordinary padding that overrides it. Center a `my-auto shrink-0`
card in a `flex-col` vertical scrollport: the auto margins center short content
and resolve to zero when content is tall, keeping its top at the padding instead
of above the scroll origin. Card width limits
resolve against that padded container (`max-w-full`), not the raw viewport.

Both are registered names rather than respelled variables, for the reason the
`--animate-*` entries give: a consumer should reach a decision through its
utility, not restate the declaration. `--height-viewport` is an `@theme inline`
entry over `--okou-viewport-height`, so `h-viewport` emits that variable
directly and `@media (display-mode: standalone)` still decides at use time — it
is not `h-dvh`, because standalone moves the variable to `100lvh`. A percentage
would not do either: `h-full` on a fixed element resolves against the viewport
rather than the height the rest of the app measures.

`p-safe` belongs to the safe-area utility family in `@okouai/ui`, which is where
a surface reaches an inset. Naming follows the ecosystem convention, so the side
is carried by the property prefix rather than repeated in a token name:

| Form                | Emits             | Use when                                               |
| ------------------- | ----------------- | ------------------------------------------------------ |
| `*-safe`            | the inset         | the surface owes exactly the system reserve            |
| `*-safe-or-{n}`     | `max(inset, n)`   | a design gutter and the reserve are the same blank     |
| `*-safe-offset-{n}` | `calc(inset + n)` | the content must clear the reserve and keep its margin |

Pick between the last two by asking whether the gutter and the reserve are one
visual blank. A page's bottom scroll gutter is: on a device with no indicator it
still wants the gutter, and on one with an indicator that strip is already
empty, so take the larger. A dialog's margin is not: the panel has an edge and a
shadow, so it clears the reserve and then keeps its own inset.

These are `@utility` rather than `@theme` entries for two reasons. `p-safe`'s
four sides carry four different values, which no single spacing token can
express; and a spacing token can only name a length, so it cannot reach the
`max()` and `calc()` forms that most call sites actually need. Registering them
is not an exception to the selector boundary: `@utility` emits into
`@layer utilities` and declares no class selector, so the policy does not see a
selector to reject.

Every one of them falls back to `env()`, so a primitive behaves in a host that
never declared the properties, and no call site repeats that decision.

Bottom-edge utilities read `--okou-safe-b`, not the raw `--sab`. The two differ
while the software keyboard is up: the keyboard covers the home indicator, so a
surface resting above the keyboard owes nothing there and the reserved strip
would show as a gap. The app collapses `--okou-safe-b` from
`:root[data-keyboard-open="true"]`, on the document root rather than a subtree,
so a body-level portal inherits the correction without any component needing
JavaScript for it. `-bottom-safe` is the exception: it extends a fill past the
viewport edge instead of keeping content clear of the indicator, so it reads the
physical `--sab` and is unaffected by the keyboard.

A class the class merger cannot classify conflicts with nothing, so both copies
survive and stylesheet order — not the caller — decides. The shared `cn()`
therefore registers `safe` as a spacing value and gives the `-or-` / `-offset-`
forms their own group validators.

`position: fixed` changes where a box is laid out, not where it sits in the DOM,
so a shell's custom properties still inherit into a fixed cover.

### Sidebar copy and nav chrome under the gradient color themes

A treatment that applies only under the gradient palettes collapses to the
variable layer rather than to a conditional selector. The raw values are defined
at `:root` under the palette attributes, and each consumer reads a registered
token that falls back to what it already had:

```css
:root[data-gradient-color-themes][data-color-theme] {
  --nav-copy: hsl(var(--okou-color-theme-hue) 10% 14.2%);
  --nav-copy-muted: hsl(var(--okou-color-theme-hue) 5% 30.6%);
  --nav-border: hsl(var(--border) / 0.5);
}
```

A dark counterpart under
`:root:is(.dark,[data-theme="dark"])[data-gradient-color-themes][data-color-theme]`
carries the same three names at their dark values. Consumers read the registered
token rather than either raw block:

```css
--color-nav-copy: var(--nav-copy, var(--color-sidebar-foreground));
--color-nav-copy-muted: var(--nav-copy-muted, var(--color-muted-foreground));
--color-nav-border: var(--nav-border, var(--color-sidebar-border));
```

When the gradient themes are on, the raw values exist and every consumer
resolves to them. Everywhere else they are unset and each consumer falls back to
the foreground or surface it already had, so both sides keep their appearance
without a conditional selector. Consumers whose value matches a registered
fallback use `text-nav-copy`, `text-nav-copy-muted` or `border-nav-border`; the
rest carry their own fallback in the utility, including
`var(--nav-copy, inherit)` where the consumer inherits its color from an
ancestor `Link` or `button` and must keep inheriting that ancestor's hover.

This narrows the contract on purpose. A scoped rule overriding an _inherited_
token on a whole subtree means any descendant spelling `border-sidebar-border`
silently takes the gradient alpha; a named utility is opted into. A future nav
descendant that wants the gradient stroke asks for `border-nav-border` by name.

`group-hover` carries Tailwind's `@media (hover: hover)` guard, so the gradient
themes do not paint the hover foreground onto a sticky tap state. Removing that
guard would need either a first-party selector or a global `hover` variant
override, and the guard is the better behaviour.

### Card geometry at the document root

`--okou-card-radius`, `--okou-chat-card-radius`, `--okou-card-shadow` and
`--okou-chat-card-shadow` are owned at `:root`, for the reason
`--okou-composer-focus-veil` records: a portaled surface is not a descendant of
the app shell, so a scoped declaration never reaches it, and a card rendered
through `SheetPortal` or `DialogContent` would resolve the radius to nothing and
fall back to square corners. The palette override follows them, keyed on the
`data-gradient-color-themes` attribute `signals/theme.ts` writes onto the
document element.

### The workspace canvas

The workspace pane's `::before` paint layer reaches its fill and gradient
through `bg-workspace-canvas` and `bg-workspace-canvas-image`, registered as
`@theme inline` entries over `--okou-workspace-canvas-fill` and
`--okou-workspace-canvas-image`. `inline` keeps the reference, so the theme and
palette attributes decide at use time.

The four variants — default and gradient palette, each in Light and Dark —
differ only in a fill color and a gradient, so they are two runtime values
keyed at `:root` rather than four selectors. Under a palette the gradient is an
ambient light from the top edge: the anchor falls from the left and the
companion from the right, each fading on an eased six-stop curve so no ellipse
edge shows, and both are gone by about half the pane's height so the composer
and transcript sit on the plain card fill. Each preset supplies the alphas at
which its two colours reach one shared OKLab distance from the canvas fill
(`--okou-color-theme-ambient-*`, with `-dark` counterparts), so the light is
equally visible under every palette rather than scaling with the anchor's
darkness. `signals/theme.ts` writes
`data-theme` and `data-gradient-color-themes` onto the document element; each
theme test wraps in `:where()` so it stays at the specificity of the rule it
refines and source order decides between them. Do not add the paired `.dark`
class: a class in the selector is a first-party class-selector declaration, and
the document-level selectors that spell it are allowlisted rather than
exemplary.

The unified chat workspace's shell paints the ground the rail stands on
through `bg-workspace-ground`, over `--okou-workspace-ground` keyed in the same
blocks, because the ground is defined against the canvas: the stop below its
fill. That is gray-100 in Light; in Dark it is gray-0 under the default canvas
and gray-50 under a palette's card. A single gray token cannot follow the fill
across the four variants, and Dark gray-100 sits above the canvas rather than
below it.

A surface inside the sheet that should read one level below the content, such
as the unified chat list, takes `bg-workspace-canvas-recessed`: the OKLab
midpoint of the canvas fill and the ground, declared once at `:root` so it
follows both through every variant. The ground spends the one clearly visible
step between the rail and the sheet; the recessed canvas is deliberately half
of it, so the list separates from the content without joining the rail.

The workspace sidebar is not such a surface. Its list is a second sheet on the
ground and takes the canvas fill itself, as
[Workspace sidebar](#workspace-sidebar) describes.

Consumers spell `before:bg-[length:100%_100%]` beside the two background
utilities. `background-size: 100% 100%` and the initial `auto auto` size a
gradient to the same box, so it is a stated rather than a load-bearing value.

Chrome inside the pane lets that canvas through. The thread header, the chat
composer's footer, the sharing bar and the shared thread's handoff bar all stay
transparent; only the cards inside them carry a fill. A pane-width surface that
paints `--background` instead assumes the canvas is a flat fill of that colour,
which holds in the neutral themes and does not under a gradient palette, where
the canvas is `--card` plus an ambient light falling from its top edge. An opaque `--background`
footer creates a visible band across that canvas. The transcript's loading
placeholder stays transparent too: painting even the canvas's own fill over it
erases its gradient. While initial events
are pending, the transcript uses `invisible` to hide its content without
unmounting the layout used for scroll restoration. Prepared content and load
errors remain visible; the placeholder never re-creates a background on its
smaller scroll-area box.

Softening the transcript's bottom edge belongs to the transcript, for the same
reason: a gradient painted over the pane can only fade toward one flat colour.
`SCROLL_FADE_Y_END` masks the scroll viewport instead, so the content fades and
the canvas behind it is left untouched in every theme.

A workspace page whose header or toolbar stays in place while its content
scrolls follows the same rule. The header stands above the scroll region rather
than being pinned inside it, and the content scrolls in `PageScrollArea`, which
fades the viewport's top edge once something has scrolled past it. Nothing then
passes beneath the header, so it needs no fill. A `sticky` strip inside a page
scroller has to occlude the content below it, and no fill a strip can paint
matches a canvas whose gradient is sized to the whole pane.

### Chat message bubbles

A Markdown frame inside a bubble asks for the bubble's block treatment by name:
pass `chatBubble` to `MarkdownEventBody` to reuse the treatment and its spacing
resets. The bubbles themselves are ordinary utilities.

The user bubble writes `bg-gray-200 text-foreground`; the assistant bubble
writes `bg-transparent border-none border-current`. The color utility is there
because `border: none` is a shorthand that also resets `border-color` to
`currentcolor`, while `border-none` sets only the style. The width is 0 either
way, so this is invisible today; it is stated so an assistant body that later
carries a border keeps the treatment it has now.

The Markdown block treatment applies to elements the Markdown library renders.
`MarkdownEventBody` takes a `chatBubble` prop and composes the whole treatment
onto the frame it already owns:

```text
[&_:is(p,[data-slot=markdown-card]):not(:where([data-markdown-ui]_*))]:my-2!
[&>*:first-child]:mt-0! [&>*:last-child]:mb-0!
[&_blockquote:not(:where([data-markdown-ui]_*))]:py-2!
[&_blockquote:not(:where([data-markdown-ui]_*))>*:first-child]:mt-0!
[&_blockquote:not(:where([data-markdown-ui]_*))>*:last-child]:mb-0!
[&_hr:not(:where([data-markdown-ui]_*))]:hidden
```

The important paragraph margin overrides the App's unlayered
`.wmde-markdown p` rule and the card slot's `my-1.5` utility. The vendored
direct-child resets are also important. Inside the vendor scope they win
because important declarations reverse the layer order. For embedded cards
outside that scope, the bubble's own direct-child utilities flush the frame
edges.

A blockquote here declares `padding: 0 1em` and a left border only, so a first
or last child's block margin has no block padding or border to stop it and
collapses straight out through the quote's own edges — as leaked space at the
bubble's top and bottom rather than as spacing inside the quote.
`[&_blockquote]:py-2!` gives the quote the bubble's 8px as block padding, where
it is both visible and contained, and `[&_blockquote>*:first-child]:mt-0!` with
its `mb-0!` sibling keeps the inner margins from adding a second, escaping copy.

The vendor's normal defaults are in `markdown-vendor`, below `utilities`.
This lets renderers such as `MarkdownTable` set layout and presentation with
ordinary utilities. The App's remaining unlayered Markdown rules still take
precedence over normal utilities.

The card slot is addressed through `data-slot="markdown-card"`. The paragraph,
quote and rule variants exclude descendants of `data-markdown-ui` so they
cannot restyle the card's contents. The slot itself keeps the surrounding message spacing.
`data-slot="chat-user-message"` identifies the user bubble for the
attachment-preview test.

Asking by name narrows the contract on purpose, the way the nav chrome above
does. The treatment reaches the three call sites that request it — the chat
transcript's Agent message, and the shared thread's rendered and rich-content
Agent messages — rather than any Markdown frame that happens to sit inside a
bubble.

### Chat thinking states

The thinking and skeleton motions are registered `--animate-*` entries, so
consumers reach them through `animate-thinking-in` and
`animate-chat-skeleton-reveal`. The spinner keeps `animate-spin` and overrides
only its duration, through `[animation-duration:1.4s]` beside
`will-change-transform`. Keyframes stay in the stylesheet, because keyframes are
not class selectors.

`ShimmerText` in `shimmer-text.tsx` owns the shimmer treatment.
`--background-image-shimmer-text` is an `@theme inline` entry, so
`bg-shimmer-text` emits the gradient with its `--muted-foreground` and
`--foreground` references intact and each theme resolves them on the element;
Tailwind's own gradient utilities interpolate in oklab and compose from three
positions, so no `bg-*` utility can express its six color stops.
`--animate-shimmer` joins the `--animate-*` entries beside it on the same
contract.

Two of its utilities need stating. `[background-size:200%_100%]` is an arbitrary
property rather than `bg-size-*`, matching the effort slider's
`[background-size:…]` beside its own aurora tokens. And
`[-webkit-background-clip:text]` stays beside `bg-clip-text` because Tailwind
emits only the unprefixed property; Chromium treats the two as aliases, so
removing the prefixed declaration is a browser-support decision rather than a
styling one.

### Table header rules and the global scrollbar treatment

The App stylesheet applies the scrollbar treatment — `scrollbar-width` and
`scrollbar-color` — to `*`, and `@okouai/ui` is consumed only by the App, which
imports that stylesheet. Do not restate those declarations on a surface. There
are no global `::-webkit-scrollbar` rules: Chrome 121+ and Safari 18.2+ ignore
them on any element that sets either standard property, and older WebKit turns
them into classic scrollbars that take layout space even where macOS overlays
scrollbars. Reach for the scrollbar utilities only where a surface wants
something other than the global treatment, as `DialogBody` does.

`Table` from `@okouai/ui` draws its own frame with `surfaceVariants` and an 8px
inset, so a table shares its radius, border and 20px text inset with every other
list. Pass frame layout such as `min-h-0` through `containerClassName`.

Rows are separated by the hairline `divider` rule that `TableCell` paints in the
1px row gap, which keeps every row the same height. `TableRow interactive` is for a
row that opens something; a row that only shows data does not hover. The frame is
a size container named `table`: hide a column with `@xl/table:table-cell` and
repeat its value under the first cell rather than scrolling it out of view.

### The Markdown code-fence copy control

`CodeBlockCopyButton` owns the copy affordance for both fence shapes: the one
the Markdown pipeline marks on every fenced block, and the one the Mermaid view
renders when a diagram's source does not parse. The App mounts no part of
`@uiw/react-markdown-preview` — it imports only the stylesheet, and parses and
renders Markdown itself — so the element is first-party markup and the control
owns its own treatment rather than borrowing the vendored sheet's.

Four spellings in that control need stating.

`text-[12px]` names the size rather than taking `text-xs`, for the reason the
badge section records: an arbitrary font-size utility emits `font-size` alone,
while `text-xs` would add a paired line height this control does not want.
`ease-[ease]` is needed for a similar reason — a Tailwind transition utility
supplies Tailwind's own `--default-transition-timing-function`, not the CSS
`ease` initial value.

The transition names its properties rather than taking `all`, as the rule above
requires for an auxiliary control revealed by hover. Only `visibility`,
`background-color` and `color` change on this control, and `visibility` has to
stay in the list: with it the control remains painted for the transition's
duration after the pointer leaves, and without it the control vanishes
instantly.

The reveal and both interaction fills spell `pre:hover &` rather than reaching
for `group-hover:`, so they also fire on a coarse pointer where a tap leaves a
sticky hover. Spelling the ancestor also raises specificity above the shared
control's own `hover:` fill, so the two stop racing inside one Tailwind layer.

The hovered fill carries `:not(:active)` because Tailwind sorts the pressed
variant first, so the hovered fill steps aside by selector rather than by source
position.

### The Mermaid fallback fence

`MermaidDiagramView` renders an ordinary code block when the parser rejects a
fence's source, and that block carries no class. No first-party declaration
matches `language-mermaid`, and the pipeline runs `rehype-prism-plus` with
`ignoreMissing: true` over a grammar bundle that carries no mermaid grammar, so
a mermaid fence is never tokenised on either path.

`lib/rehype-mermaid.ts` does spell the class, and that use is in a different
category. It reads the class off a tree it did not author, to recognise a
Mermaid fence before a diagram marker replaces it: `marked` writes the class for
a Markdown fence, and a message carrying raw
`<pre><code class="language-mermaid">` HTML writes it directly. Both are
external DOM contracts being parsed, not first-party styling, so neither the
policy nor `no-unknown-classes` counts them — the policy only counts the tokens
the allowlist names, and the rule reads class attributes only. Page tests that
query `code.language-mermaid` likewise match
pipeline-generated markup, not this component.

### Markdown card block spacing

A Markdown card slot spells its block rhythm as `my-1.5`, which emits
`calc(var(--spacing) * 1.5)` over the default `0.25rem`. It emits `margin-block`
where a `margin-top`/`margin-bottom` pair would set two physical edges; the App
has no vertical writing mode, so the two resolve the same way.

`.wmde-markdown > :first-child` and `> :last-child` are unlayered, so they zero
the outer margin of a first or last card and the utility applies everywhere
else. The `.wmde-markdown p` selector is a `third-party-dom-adapter` entry, one
of the seven `.wmde-markdown` rules that declare a margin.

### Toast styling under an unlayered stylesheet

The default warning SVG owns its literal amber utility. Toast font uses
`font-family-sans` on the toast itself: Sonner declares its font on the parent
toaster, so this direct declaration wins over inheritance without `!important`.
Per-toast inline font overrides still win. Do not move that utility onto the
toaster, where Sonner's unlayered declaration would override it.

Sonner 2.0.7 injects its stylesheet into `document.head` at module load,
unlayered. Normal utilities cannot override its surface, description or button
rules, regardless of selector specificity.

`AppToaster` subscribes to the application's resolved `theme$`, initialized
before the first render from the shared cookie or system preference. The shared
component accepts Sonner's `theme` prop without importing application signals.
Its supported `--normal-bg`, `--normal-text` and `--normal-border` variables map
to `popover`, `popover-foreground` and `border`. These shared values are HSL
channels, so each mapping wraps them in `hsl()`. Variables inherit from the
document through the body portal and follow palette changes without remounting.
Caller `style` values override these defaults; Sonner's rich-color and inverted
surface rules remain available.

Action and cancel colors use Sonner's `actionButtonStyle` and
`cancelButtonStyle` options with the primary and muted token pairs. Per-toast
button styles retain upstream precedence, and caller `toastOptions` still
replace the wrapper defaults. The description has no upstream color variable or
style slot, so that slot alone needs important text utilities. Rich-color and
inverted descriptions inherit their surface foreground instead of the muted
token. This is a third-party cascade adapter, not a pattern for business UI.
A reversible action such as Undo spreads the wrapper's `TEXT_TOAST_ACTION`
into the toast options instead of defining its own button style.

Sonner owns the resting shadow and keyboard focus shadows. A normal `shadow-lg`
utility cannot override its unlayered shadow. Do not make a resting shadow
important, because it would suppress the focus indicator.
Geometry utilities keep their existing precedence and use Sonner's
`data-sonner-toaster` attribute as the ancestor hook.

### The standalone PWA fixed cover

A `fixed inset-0` cover is clipped by the visual viewport, so in a standalone
PWA it stops short of the bottom safe inset. The artifact-preview dialog
backdrop writes `[@media(display-mode:standalone)]:bottom-[calc(-1*var(--sab))]`
to paint to the physical edge while its content keeps its safe-area padding.

Tailwind has no `display-mode` variant, and this is a genuine environment
condition rather than a token decision, so it stays an arbitrary variant over an
arbitrary value — the shape the existing `[@media(hover:hover)]:` call sites
use. The utility has to win against the `inset-0` on the same element, and it
does: Tailwind emits the `inset` shorthand before the `bottom` longhand inside
`@layer utilities`, and `cn()` keeps both, because a modifier-prefixed
`bottom-*` never conflicts with an unprefixed `inset-0`.

## Exception boundary

Only two exception kinds exist:

- `global-environment` covers document-level browser or theme state that cannot
  be represented by a component utility.
- `third-party-dom-adapter` covers DOM or isolated documents whose element
  classes are owned outside the business component.

They are recorded in three shapes: a `selectors` entry for a CSS rule, a
`styleInjections` entry for an injected stylesheet, and a `classDependencies`
entry for a class a component must put on an element because a third party's
DOM contract keys on it. A `vendorFiles` entry pins a whole vendored stylesheet
by hash.

Hosted Clerk authentication does not use a third-party DOM adapter. It stays on
Clerk's public appearance API under the narrower rules in
[Clerk customization](#clerk-customization).

Every exception identifies the exact file and selector or injected-style
fingerprint, its owner, rationale, and removal condition. Third-party adapters
also identify their upstream DOM owner. A styling convenience, missing utility,
or existing first-party convention is not an exception. Vendored CSS is pinned
by exact path and SHA-256 rather than by a directory-wide ignore.

A `selectors` entry matches exactly: the file, the enclosing conditional
at-rules, the nested selector ancestry, and the selector itself all have to
agree, so the same rule moved under a different media query is a different
selector. Normally only a rule that spells a class needs an entry, but a
class-qualified `@scope` qualifies every declaration inside it, so its `:scope`,
`&`, and bare element rules count as first-party class declarations too. Any
first-party class-selector rule the allowlist does not name fails lint — there
is no grandfathered set behind it. The check runs both ways: an entry that no
longer matches a rule also fails, so removing the CSS means removing the entry
in the same change.

### Third-party attribution of borrowed class names

A class that looks like a vendor's is not automatically that vendor's. The
exception boundary follows who authors the element, not who the name resembles.
A first-party element borrowing a vendor fingerprint to reach a first-party rule
is legacy debt, not an adapter, and takes a utility instead.

An icon stroke is `stroke-icon`. Tailwind resolves `stroke-*` against
`--stroke-width-*` before it falls back to a bare number, so the token lives at
`--stroke-width-icon` and emits `stroke-width: var(--stroke-width-icon)` as a
plain named utility — the same shape the emoji spans use with
`font-family-emoji`: a registered token read through its own namespace, not a
custom property threaded through an arbitrary or data-type-hinted utility. Bare
`stroke-2` keeps working, because the namespace lookup only precedes the numeric
fallback. The two `lucide` rules remain for the real `lucide-react` DOM,
including the allowlisted `svg.lucide-ellipsis circle` entry.

Sonner's actual contract is the `[data-sonner-toaster]` attribute it puts on its
own list element; the shared wrapper uses that attribute rather than inventing
a `toaster` class. `wmde-markdown` in `markdown-frame.tsx` remains a
`classDependencies` entry in `turbo/style-allowlist.json`, because the renderer's
stylesheet requires that class.

An entry authorizes a count in a file, not a class. A second use in the same
file fails lint, any use in another file fails, and so does a count that has
fallen — lower it in the allowlist, or delete the entry. Uses are counted at the
consuming attribute or call, resolving local constants, imported aliases, and
re-exports, so passing an already-authorized constant to a second component is a
new dependency rather than a free one. A class a first-party element invents for
itself is not this kind of exception, however vendor-like the name reads — the
borrowed-name rule above is what separates the two.

## Clerk Customization

This section defines the styling boundary for the hosted Clerk authentication UI
under `turbo/apps/platform/src/views/auth-v1` and the standalone `UserProfile`
dialog for account settings. The goal is a branded, legible,
accessible auth surface that continues to use Clerk's public customization
contract.

### Clerk ownership

The code that owns the DOM also owns its control styling and states.

| Surface           | Owner       | Application responsibility                                                                                    |
| ----------------- | ----------- | ------------------------------------------------------------------------------------------------------------- |
| Auth page canvas  | Application | Background, safe areas, centering, theme toggle, and brand navigation through `AuthShell`                     |
| Hosted Clerk card | Clerk       | Internal DOM, controls, spacing, validation, focus behavior, and authentication states                        |
| Clerk adaptation  | Application | Semantic variables, official Clerk options, card frame, wordmark, and narrowly justified public element slots |

### Clerk sources of truth

| Concern                                                   | Source                                                                 |
| --------------------------------------------------------- | ---------------------------------------------------------------------- |
| Provider-level semantic variables and Clerk cascade layer | `turbo/apps/platform/src/views/auth-v1/provider-appearance.ts`         |
| Shared auth options and public element slots              | `turbo/apps/platform/src/views/auth-v1/clerk-auth-appearance.ts`       |
| Shared page canvas and brand shell                        | `turbo/apps/platform/src/views/auth/auth-shell.tsx`                    |
| Clerk layer order and card geometry                       | `turbo/apps/platform/src/views/css/index.css`                          |
| Exact browser artifact versions                           | `turbo/apps/platform/src/lib/clerk-versions.ts` and its `package.json` |
| Hosted sign-up and sign-in smoke                          | `e2e/tests/02-browser/brw-t01-platform-e2e.bats`                       |
| Application auth behavior                                 | `turbo/apps/platform/src/views/auth-v1/__tests__`                      |

The current contract has two appearance levels. Provider appearance maps
application semantics into Clerk and assigns Clerk's stylesheet to its own
cascade layer:

```ts
return {
  cssLayerName: "clerk",
  variables: {
    colorBackground: "hsl(var(--card))",
    colorForeground: "hsl(var(--foreground))",
    colorPrimary: "hsl(var(--brand-text))",
    colorNeutral: "hsl(var(--foreground))",
    colorRing: "hsl(var(--ring))",
    colorDanger: "hsl(var(--destructive))",
  },
};
```

Clerk derives its border scale from `colorNeutral`. Do not map the application's
`--border` token through Clerk's `colorBorder`: hosted controls also use a local
`--border` variable, so the deferred value can resolve against the wrong owner.

Provider appearance must not contain `elements`. Authentication-specific
element overrides belong on `SignIn`, `SignUp`, and imperative SignIn dialogs,
so unrelated Clerk surfaces cannot inherit them.

Shared auth appearance selects an official Clerk theme and options, then adapts
only public slots. Page-mounted `SignIn` / `SignUp` and imperative
`clerk.openSignIn()` dialogs must use the same appearance builder:

```ts
return {
  theme: "simple",
  options: {
    elevation: "raised",
    logoLinkUrl: authBrand.homeUrl,
    socialButtonsPlacement: "top",
  },
  elements: {
    rootBox: "...",
    cardBox: "...",
    card: "...",
    logoImage: "...",
  },
};
```

This abbreviated example describes the shape, not a permanent element-key
allowlist. A public slot such as `otpCodeFieldInput` may be added for an
observed legibility or interaction defect. That does not authorize styling all
Clerk controls for visual parity with an application-owned form.

Clerk's styles sit between base styles and application components/utilities:

```css
@layer theme, base, clerk, components, markdown-vendor, utilities;
```

This layer order lets Tailwind classes supplied through public Clerk slots win
through the normal cascade. It removes any need for specificity escalation.

### Allowed Clerk customization

Use the smallest public contract that resolves the observed problem:

1. Fix page background, scrolling, safe-area, or brand navigation in
   `AuthShell` or the auth page wrapper, because the application owns that DOM.
2. Change a provider variable when a semantic color, font, or radius mapping is
   wrong for every hosted auth state.
3. Prefer an official Clerk `theme` or `options` setting when it expresses the
   requirement.
4. Add one component-level `appearance.elements` slot when the real Clerk UI
   has a concrete contrast, focus, overflow, visibility, or accessibility
   defect. Use Tailwind classes and existing semantic tokens.
5. Keep the override on the public slot itself. Do not reach into descendants
   that Clerk owns.

The stopping condition is that every required flow is usable, readable,
keyboard-focusable, and free of overflow, while the page shell, brand, and card
frame remain coherent with the application. Differences in Clerk's internal
spacing or control treatment are acceptable after that condition is met.

### Prohibited Clerk customization

In production auth code:

- Do not inject `<style>`, import a route-owned stylesheet, use inline styles,
  or add CSS-in-JS element objects.
- Do not use `!important`.
- Do not target `.cl-*`, generated `cl-internal-*` classes, `[class*=...]`,
  `data-localization-key`, element structure, or `:has()`.
- Do not query or mutate Clerk's rendered DOM to apply styling.
- Do not add overrides only to force Clerk's controls to imitate an
  application-owned implementation.

If a product requirement needs broad control over Clerk's internal layout or
states and its public slots cannot express it, revisit the product requirement
or explicitly choose an application-owned surface. Do not turn the hosted UI
into an internal-DOM adapter.

### Clerk lint

Run the focused check from `turbo/apps/platform`:

```bash
pnpm lint:clerk-customize
```

The check scans production TypeScript under `src/views/auth-v1` and rejects the
unsafe patterns above. It intentionally excludes tests: deployed E2E may locate
`.cl-*` elements to observe the real third-party UI, but production styling
must not depend on those selectors.

Passing lint proves only that the known unsafe mechanisms are absent. A new
public element override still needs a concrete defect, the narrowest affected
slot, semantic tokens, and relevant UI verification.

### Clerk verification and upgrades

Platform Vitest replaces `@clerk/react` at the external package boundary. Those
tests verify application routing, props, loading, redirects, and lifecycle;
they are not visual evidence for hosted Clerk markup.

The dedicated Bats browser smoke completes hosted Clerk sign-up and sign-in on
the deployed app. Platform Vitest covers app-owned auth behavior, including
routing, theme bindings, resource failures, and redirect handling. The routine
Playwright gate covers chat send-and-reply rather than auth presentation.

Clerk browser artifacts are exact-version contracts. The package versions and
the constants in `turbo/apps/platform/src/lib/clerk-versions.ts` must stay
aligned; runtime loading rejects a mismatched UI version. An upgrade must pass
the hosted Clerk Bats smoke and the Platform auth tests. Visual presentation is
not an automated Playwright gate.

## Enforcement and feedback

Run the complete check from `turbo`:

```bash
pnpm lint:style
```

The check has four layers:

1. The repository policy checks every first-party CSS class-selector
   declaration, class dependency count, injected-style fingerprint, and vendored
   file hash against `turbo/style-allowlist.json`, and validates that the
   allowlist's own entries carry their required metadata. It also enforces
   [primary button colors](#primary-button-colors) across App and shared UI sources.
2. `@eslint/css` parses first-party CSS with Tailwind v4 syntax and disallows
   inline ESLint configuration for this check.
3. `eslint-plugin-better-tailwindcss/no-unknown-classes` validates component
   class strings against the real App Tailwind entry point, ignoring only the
   allowlisted class dependency tokens.
4. `no-restricted-syntax` rejects hand-written border widths, pointer cursors,
   opacity transitions on hover, `transition-all`, `white` and `black` colors,
   `::-webkit-scrollbar`, selection drawn with a ring, native `title` on `<a>`
   and `<button>`, links rendered through a shared button, and DOM queries by
   styling class. It reads one string at a time without type information, so
   review classes that are split across `cn()` arguments.

The policy needs no Git history and no reference commit: the allowlist is the
whole expectation, so the same command gives the same answer on a branch, in the
merge queue, and on a contributor's machine. An unreadable or malformed
`style-allowlist.json` fails it outright.

CI runs this as the independent required `lint-style` job. The pre-commit hook
runs the fast repository policy so the most actionable boundary failures are
returned before push. Both policy diagnostics and the full lint command's
failure output direct contributors to `docs/app/styles.md` for the style guide. The
full command keeps a failing exit status for policy, CSS, Tailwind, or test
failures.

When a style check fails, read this guide and replace business styling with the
appropriate Tailwind utilities and registered tokens. When a change removes CSS
or a class an entry covers, remove that entry in the same change. Do not
suppress the check or add a business styling exception to make it pass.

## App palette previews

`bg-palette-anchor bg-palette-gradient` renders the color-theme anchor and its
fixed companion gradient. These App-owned domain utilities use `@theme inline`
so each element resolves its own `data-color-theme` anchor/companion instead of
inheriting the selected document palette. The 135-degree gradient and 52% sRGB
midpoint are identical in Light/Dark; consumer geometry stays at the call site.
