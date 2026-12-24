import { readFileSync } from "node:fs";
import { resolve } from "node:path";

import css from "@eslint/css";
import betterTailwindcss from "eslint-plugin-better-tailwindcss";
import { tailwind4 } from "tailwind-csstree";
import tseslint from "typescript-eslint";

const allowlist = JSON.parse(
  readFileSync(resolve(import.meta.dirname, "style-allowlist.json"), "utf8"),
);

// The classes an allowlisted third-party DOM dependency puts on an element. The
// policy owns which file may carry each one and how often; this only keeps the
// unknown-class rule from flagging a name that is authorized somewhere.
const allowlistedClasses = allowlist.classDependencies.map((entry) => {
  return entry.token;
});

function exactRegex(value) {
  return `^${value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&")}$`;
}

// The stroke weights live in `@theme`, so a component asks for a border and the
// system decides how thick it is. These catch the two ways a component can open
// a second registry for that decision: an arbitrary-length border utility, and a
// width written into a `style` prop. A bare `border-2` is deliberately still
// allowed — it is geometry that is not a boundary (a dashed drop target, a
// spinner's ring, a switch track's inset), which is a different decision rather
// than a competing value for this one. Selection is not on that list: see
// "Stroke weight" in docs/app/styles.md.
const ARBITRARY_BORDER_WIDTH_CLASS =
  "border(-[xytblrse])?-\\[[0-9.]+(px|rem|em)\\]";
const strokeWidthRestrictions = [
  {
    selector: `Literal[value=/${ARBITRARY_BORDER_WIDTH_CLASS}/]`,
    message:
      "Do not hand-write a border width. Use `border` for the shared hairline, or `border-(length:--border-width-emphasis)` for a line that is itself the signal. See docs/app/styles.md.",
  },
  {
    selector: `TemplateElement[value.raw=/${ARBITRARY_BORDER_WIDTH_CLASS}/]`,
    message:
      "Do not hand-write a border width. Use `border` for the shared hairline, or `border-(length:--border-width-emphasis)` for a line that is itself the signal. See docs/app/styles.md.",
  },
  {
    selector:
      "Property[key.name=/^border(Block|Inline|Top|Right|Bottom|Left)?(Start|End)?Width$/]",
    message:
      "A border width in a `style` prop is a second registry for a decision the stroke tokens own. Move it to a Tailwind utility. See docs/app/styles.md.",
  },
  {
    selector:
      "Property[key.name='border'] Literal[value=/^[0-9.]+(px|rem|em)/]",
    message:
      "A literal border width in a `style` prop is a second registry for a decision the stroke tokens own. Read a registered token instead, e.g. `var(--border-width-emphasis) solid …`. See docs/app/styles.md.",
  },
  {
    selector:
      "Property[key.name='border'] TemplateElement[value.raw=/^[0-9.]+(px|rem|em)/]",
    message:
      "A literal border width in a `style` prop is a second registry for a decision the stroke tokens own. Read a registered token instead, e.g. `var(--border-width-emphasis) solid …`. See docs/app/styles.md.",
  },
];

// Cursor follows the element, not the click handler: a link (an anchor or
// Router `Link` with a destination) draws the browser's pointer by itself, and
// buttons and other controls keep the default arrow, as native apps do. A
// hand-written pointer only ever lands on a non-link, so it is the one cursor
// that is never needed. Non-native control hosts (`<summary>`, a row `<label>`,
// an option row, a span-based switch) state `cursor-default` instead, so text
// inside them does not show the I-beam. See "Cursor" in docs/app/styles.md.
const POINTER_CURSOR_CLASS =
  "(^|[\\s:])!?cursor-(pointer|\\[pointer\\])!?($|\\s)";
const POINTER_CURSOR_MESSAGE =
  "Links draw the pointer cursor natively; buttons and controls keep the default arrow. Remove the pointer cursor, use `cursor-default` on a non-native control host, or make real navigation an anchor or Router `Link`. See docs/app/styles.md.";
const cursorRestrictions = [
  {
    selector: `Literal[value=/${POINTER_CURSOR_CLASS}/]`,
    message: POINTER_CURSOR_MESSAGE,
  },
  {
    selector: `TemplateElement[value.raw=/${POINTER_CURSOR_CLASS}/]`,
    message: POINTER_CURSOR_MESSAGE,
  },
  {
    selector: "Property[key.name='cursor'] Literal[value=/^\\s*pointer\\s*$/]",
    message: POINTER_CURSOR_MESSAGE,
  },
  {
    selector: "Property[key.value='cursor'] Literal[value=/^\\s*pointer\\s*$/]",
    message: POINTER_CURSOR_MESSAGE,
  },
];

// Controls and previews revealed by hover change opacity immediately, because a
// temporary compositing layer makes nearby content flicker in Safari. This reads
// one class string at a time; `data-hovering:`, which the shared scrollbar uses
// for Base UI's fade, is not a hover variant and does not match.
const OPACITY_TRANSITION_CLASS =
  "(^|[\\s:])transition(-opacity|-all|-\\[[^\\]\\s]*opacity[^\\]\\s]*\\])?($|\\s)";
const HOVER_OPACITY_CLASS = "(^|[\\s:])(group-|peer-)?hover[^\\s:]*:opacity-";
const HOVER_OPACITY_TRANSITION = `^(?=[\\s\\S]*${OPACITY_TRANSITION_CLASS})(?=[\\s\\S]*${HOVER_OPACITY_CLASS})`;
const HOVER_OPACITY_TRANSITION_MESSAGE =
  "Opacity that changes on hover must change immediately: the transition makes nearby content flicker in Safari. Remove the opacity transition. If other properties still animate, name them, e.g. `transition-transform`. See docs/app/styles.md.";
const hoverOpacityRestrictions = [
  {
    selector: `Literal[value=/${HOVER_OPACITY_TRANSITION}/]`,
    message: HOVER_OPACITY_TRANSITION_MESSAGE,
  },
  {
    selector: `TemplateElement[value.raw=/${HOVER_OPACITY_TRANSITION}/]`,
    message: HOVER_OPACITY_TRANSITION_MESSAGE,
  },
];

// Shared buttons already drop `title`. This covers the native elements.
const nativeTitleRestrictions = [
  {
    selector:
      "JSXOpeningElement[name.name=/^(a|button)$/] > JSXAttribute[name.name='title']",
    message:
      "Browser tooltips must not be used in application controls. Remove `title` and name an icon control with `aria-label`. If a hover hint helps a standalone toolbar control, use `showTooltip` on a shared button or `TooltipHint` around a link. See docs/app/styles.md.",
  },
];

const interactionRestrictions = [
  ...cursorRestrictions,
  ...hoverOpacityRestrictions,
  ...nativeTitleRestrictions,
];

const productionSourceFiles = [
  "apps/platform/src/**/*.{ts,tsx}",
  "packages/ui/src/**/*.{ts,tsx}",
];
const testAndFixtureFiles = [
  "**/__tests__/**",
  "**/test/**",
  "**/tests/**",
  "**/mocks/**",
  "**/test-fixtures/**",
  "**/*.test.{ts,tsx}",
  "**/*.spec.{ts,tsx}",
  "apps/platform/src/test/**",
  "packages/ui/src/test/**",
];

export default [
  {
    files: ["apps/platform/src/**/*.css", "packages/ui/src/**/*.css"],
    ignores: [
      "apps/platform/src/views/css/vendor/uiw-react-markdown-preview-5.2.0.css",
    ],
    language: "css/css",
    languageOptions: {
      customSyntax: tailwind4,
    },
    plugins: { css },
    rules: {
      "css/no-empty-blocks": "error",
    },
  },
  {
    files: productionSourceFiles,
    ignores: testAndFixtureFiles,
    languageOptions: {
      parser: tseslint.parser,
      parserOptions: {
        ecmaFeatures: { jsx: true },
        sourceType: "module",
      },
    },
    plugins: {
      "better-tailwindcss": betterTailwindcss,
    },
    settings: {
      "better-tailwindcss": {
        cwd: resolve(import.meta.dirname, "apps/platform"),
        detectComponentClasses: false,
        entryPoint: resolve(
          import.meta.dirname,
          "apps/platform/src/views/css/index.css",
        ),
        tsconfig: resolve(import.meta.dirname, "apps/platform/tsconfig.json"),
      },
    },
    rules: {
      "better-tailwindcss/no-unknown-classes": [
        "error",
        {
          attributes: ["class", "className", "contentClassName"],
          ignore: allowlistedClasses.map(exactRegex),
        },
      ],
      "no-restricted-syntax": [
        "error",
        ...strokeWidthRestrictions,
        ...interactionRestrictions,
      ],
    },
  },
  {
    // Each file is exempt for its own reason, recorded at its own call site:
    //
    // - `chat-card.tsx` pins a whole pixel because a fractional border visibly
    //   repaints when the card's content resolves, so the edge flickers as an
    //   image or an iframe lands inside it. `docs/app/styles.md` records this.
    // - `mermaid-diagram.tsx` pins one only to preserve the width the rule it
    //   replaced drew. That is a weaker argument than the flicker one and is
    //   worth re-examining on its own merits; it is carried unchanged here
    //   rather than settled by a guard that was not written for it.
    //
    // Neither is a competing opinion about how thick a border is. The
    // exemption covers stroke width only; the other restrictions still apply.
    files: [
      "apps/platform/src/views/components/mermaid-diagram.tsx",
      "apps/platform/src/views/okou-page/components/chat-card.tsx",
    ],
    rules: {
      "no-restricted-syntax": ["error", ...interactionRestrictions],
    },
  },
];
