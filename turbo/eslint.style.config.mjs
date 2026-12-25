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

// Reports a class pattern in a plain string and in a template literal.
function restrictClass(pattern, message) {
  return [
    { selector: `Literal[value=/${pattern}/]`, message },
    { selector: `TemplateElement[value.raw=/${pattern}/]`, message },
  ];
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
const hoverOpacityRestrictions = restrictClass(
  HOVER_OPACITY_TRANSITION,
  HOVER_OPACITY_TRANSITION_MESSAGE,
);

// Shared buttons already drop `title`. This covers the native elements.
const nativeTitleRestrictions = [
  {
    selector:
      "JSXOpeningElement[name.name=/^(a|button)$/] > JSXAttribute[name.name='title']",
    message:
      "Browser tooltips must not be used in application controls. Remove `title` and name an icon control with `aria-label`. If a hover hint helps a standalone toolbar control, use `showTooltip` on a shared button or `TooltipHint` around a link. See docs/app/styles.md.",
  },
];

// `white` and `black` swap in Dark, so a fixed fill under them loses its contrast
// and a scrim lightens the image it should dim. `\x2F` is the opacity slash:
// a selector's regular expression cannot contain a literal one.
const THEME_FLIPPED_COLOR_CLASS =
  "(^|[\\s:!])(text|bg|border(-[xytblrse])?|divide(-[xy])?|outline|ring|ring-offset|inset-ring|shadow|inset-shadow|drop-shadow|text-shadow|fill|stroke|from|via|to|decoration|placeholder|caret|accent)-(white|black)($|[\\s!\\x2F])";
const themeFlippedColorRestrictions = restrictClass(
  THEME_FLIPPED_COLOR_CLASS,
  "`white` and `black` swap in Dark. Use `text-on-filled` for content on a fixed dark or colored fill, `bg-overlay` for a scrim or a media backdrop, and `bg-card` or `text-foreground` for a surface that follows the theme. See docs/app/styles.md.",
);

// `transition-all` also animates properties that nobody chose, such as layout,
// a focus ring or a theme change.
const transitionAllRestrictions = restrictClass(
  "(^|[\\s:!])transition-all($|[\\s!])",
  "Name the properties that change, e.g. `transition-colors` or `transition-[scale,border-color]`, instead of `transition-all`. See docs/app/styles.md.",
);

const webkitScrollbarRestrictions = restrictClass(
  "::-webkit-scrollbar",
  "Every supported browser ignores `::-webkit-scrollbar` next to the standard properties. Use `[scrollbar-width:none]` or the shared scroll components. See docs/app/styles.md.",
);

// A focus variant in the same chain, e.g. `aria-pressed:focus-visible:ring-2`, is
// the focus indicator and stays allowed.
const selectionRingRestrictions = restrictClass(
  "(^|\\s)(?!\\S*focus)\\S*(aria-(pressed|selected|checked|current)|data-(selected|checked|pressed|active|current))\\S*:ring(-|$|\\s)",
  "Selection is never a ring: `ring-*` belongs to the focus indicator. Recolor the border, e.g. `aria-pressed:border-primary`. See docs/app/styles.md.",
);

// Base UI's Button adds button semantics to whatever it renders.
const buttonLinkRestrictions = [
  {
    selector:
      "JSXOpeningElement[name.name=/^(Button|IconButton|ToggleButton)$/] > JSXAttribute[name.name='render'] JSXOpeningElement[name.name=/^(a|Link)$/]",
    message:
      "Do not render a link through a button. Use an anchor or Router `Link` with `buttonVariants`. See docs/app/styles.md.",
  },
];

// Matches a class selector outside an attribute selector, so
// `[data-file="a.png"]` is allowed.
const CLASS_SELECTOR = "^([^\\[]|\\[[^\\]]*\\])*?\\.[A-Za-z_-]";
const DOM_QUERY_CALL =
  "CallExpression[callee.property.name=/^(querySelector|querySelectorAll|closest|matches)$/]";
const CLASS_QUERY_MESSAGE =
  "Do not find an element by its styling class: a visual change would break the behavior. Query a semantic role or a behavior-specific data attribute. See docs/app/styles.md.";
const classQueryRestrictions = [
  {
    selector: `${DOM_QUERY_CALL} > Literal.arguments[value=/${CLASS_SELECTOR}/]`,
    message: CLASS_QUERY_MESSAGE,
  },
  {
    selector: `${DOM_QUERY_CALL} > TemplateLiteral.arguments > TemplateElement[value.raw=/${CLASS_SELECTOR}/]`,
    message: CLASS_QUERY_MESSAGE,
  },
  {
    selector: "CallExpression[callee.property.name='getElementsByClassName']",
    message: CLASS_QUERY_MESSAGE,
  },
];

const commonRestrictions = [
  ...cursorRestrictions,
  ...hoverOpacityRestrictions,
  ...nativeTitleRestrictions,
  ...themeFlippedColorRestrictions,
  ...transitionAllRestrictions,
  ...webkitScrollbarRestrictions,
  ...selectionRingRestrictions,
  ...buttonLinkRestrictions,
  ...classQueryRestrictions,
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
        ...commonRestrictions,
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
      "no-restricted-syntax": ["error", ...commonRestrictions],
    },
  },
];
