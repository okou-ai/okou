import { zodConfig } from "@okouai/eslint-rules/zod";
import { clientContractsPlugin } from "@okouai/eslint-rules/client-contracts";
import { clientContractImportManifest } from "@okouai/api-contracts/client/imports";
import { createHash } from "node:crypto";
import { globSync, readFileSync } from "node:fs";
import { resolve } from "node:path";

import { config as baseConfig, oxlint } from "@okouai/eslint-config/base";
import ccstatePlugin from "@okouai/eslint-rules/ccstate";
import pluginReactHooks from "eslint-plugin-react-hooks";
import pluginReact from "eslint-plugin-react";

const eslintCacheInputPaths = globSync(
  [
    "eslint.config.js",
    "package.json",
    "../../package.json",
    "../../pnpm-lock.yaml",
    "../../pnpm-workspace.yaml",
    "../../turbo.{json,jsonc}",
    "../../{apps,packages}/*/turbo.{json,jsonc}",
    "../../packages/eslint-config/**/*.{js,cjs,mjs,json}",
    "../../packages/eslint-rules/package.json",
    "../../packages/eslint-rules/src/ccstate/**/*.ts",
    "../../packages/eslint-rules/src/zod/**/*.ts",
    "../../packages/eslint-rules/src/client-contracts/**/*.ts",
    "../../packages/api-contracts/src/client/imports.ts",
  ],
  {
    cwd: import.meta.dirname,
    exclude: [
      "../../packages/eslint-config/**/*.node.js",
      "../../packages/eslint-rules/src/ccstate/__tests__/**",
      "../../packages/eslint-rules/src/zod/__tests__/**",
      "../../packages/eslint-rules/src/client-contracts/__tests__/**",
    ],
  },
).sort();
const eslintCacheHash = createHash("sha256");

// Cached results must only depend on the linted file, its calculated config,
// and the inputs above. Add new external inputs here before enabling a rule
// that reads them; type-aware or other cross-file rules need broader invalidation.
for (const inputPath of eslintCacheInputPaths) {
  eslintCacheHash.update(inputPath).update("\0");
  eslintCacheHash
    .update(readFileSync(resolve(import.meta.dirname, inputPath)))
    .update("\0");
}

const eslintCacheFingerprint = eslintCacheHash.digest("hex");

const runtimeImportRestrictions = Object.freeze([
  Object.freeze({
    name: "ably",
    allowTypeImports: true,
    message:
      "Use src/lib/ably-realtime.ts for the modular runtime; direct imports are type-only.",
  }),
  Object.freeze({
    name: "@clerk/clerk-js",
    message:
      "Use src/lib/clerk-runtime.ts so Clerk loads the official browser runtime without bundled wallet adapters.",
  }),
]);

const networkEventMessage =
  "Leave connection recovery to the Ably SDK. Refresh from domain notifications. See docs/app/realtime.md.";
const browserGlobal = "/^(window|globalThis|self)$/";
const networkEventRestrictions = Object.freeze([
  {
    selector: [
      "CallExpression",
      ":matches([arguments.0.value=/^(online|offline)$/], [arguments.0.quasis.0.value.cooked=/^(online|offline)$/][arguments.0.expressions.length=0])",
      ":matches([callee.name='addEventListener'],",
      `[callee.object.name=${browserGlobal}]`,
      ":matches([callee.property.name='addEventListener'], [callee.property.value='addEventListener']))",
    ].join(""),
    message: networkEventMessage,
  },
  {
    selector: `MemberExpression[object.name=${browserGlobal}]:matches([property.name=/^(on)?(online|offline)$/], [property.value=/^(on)?(online|offline)$/])`,
    message: networkEventMessage,
  },
]);

const runtimeSyntaxRestrictions = Object.freeze([
  ...networkEventRestrictions,
  {
    // Only the optional formula renderer, diff viewer, diagram engine, HTML preview CSS rewriter and terminal load on demand.
    selector:
      "ImportExpression:not([source.value='katex']):not([source.value='ghostty-web']):not([source.value='@pierre/diffs']):not([source.value='@okouai/mermaid-lite']):not([source.value='css-tree'])",
    message:
      'Dynamic JavaScript imports other than import("katex"), import("ghostty-web"), import("@pierre/diffs"), import("@okouai/mermaid-lite") and import("css-tree") are not allowed. Keep application code in the single bundle; locale resources remain separate JSON assets.',
  },
  {
    selector: "CallExpression[callee.property.name='then']",
    message:
      "Promise.then is not allowed. Use await and derive UI from loadables; see docs/app/platform-ccstate.md.",
  },
  {
    selector: "CallExpression[callee.property.name='catch']",
    message:
      "Promise.catch is not allowed. Let accept errors propagate and derive UI from loadables. See docs/app/signals/onRejection.md for infrastructure exceptions and docs/app/signals/tapError.md for swallowing misuses.",
  },
  {
    selector: "NewExpression[callee.name='Date'][arguments.length=0]",
    message:
      "Use nowDate() from src/lib/time instead of new Date() so tests can control the platform clock.",
  },
]);

// Intl formatters are built once per locale and options as computed signals in
// src/signals/locale-formatters.ts. Constructing one per call repeats the
// locale-data lookup, which dominated render time in long artifact lists.
const intlFormatterRestrictions = Object.freeze([
  {
    selector: "NewExpression[callee.object.name='Intl']",
    message:
      "Read a memoized Intl formatter from src/signals/locale-formatters.ts with get/useGet instead of constructing one here.",
  },
  {
    selector:
      "CallExpression[callee.property.name=/^toLocale(Date|Time)?String$/][arguments.length>0]",
    message:
      "toLocale*String with a locale or options constructs an Intl formatter on every call. Use a formatter from src/signals/locale-formatters.ts.",
  },
]);

const testSyntaxRestrictions = Object.freeze([
  {
    selector: "AwaitExpression > CallExpression[callee.name='click']",
    message:
      "click() is synchronous, so awaiting it hides what the test waits for. Remove `await` and await the observable result. See docs/app/app-testing.md.",
  },
  {
    selector: "ExpressionStatement > CallExpression[callee.name='setupPage']",
    message:
      "Await setupPage(): otherwise the test can end before the page starts and pass without checking it. See docs/app/app-testing.md.",
  },
  {
    selector:
      "ExpressionStatement > CallExpression[callee.object.name=/^(user|userEvent)$/]",
    message:
      "Await every userEvent operation: otherwise the assertion runs before the interaction finishes. See docs/app/app-testing.md.",
  },
]);

/** @type {import("eslint").Linter.Config[]} */
export default [
  ...baseConfig,
  zodConfig,
  {
    files: ["src/**/*.{ts,tsx}"],
    ignores: [
      "src/**/__tests__/**",
      "src/**/__benches__/**",
      "src/mocks/**",
      "src/test/**",
      "src/**/*.{test,spec,bench}.{ts,tsx}",
    ],
    plugins: { "client-contracts": clientContractsPlugin },
    rules: {
      "client-contracts/prefer-client-descriptors": [
        "error",
        {
          modules: clientContractImportManifest,
          contractsDirectory: resolve(
            import.meta.dirname,
            "../../packages/api-contracts/src/contracts",
          ),
        },
      ],
    },
  },
  {
    ...pluginReact.configs.flat.recommended,
    settings: {
      react: { version: "detect" },
      "okou/eslint-cache-fingerprint": eslintCacheFingerprint,
    },
  },
  {
    plugins: {
      "react-hooks": pluginReactHooks,
    },
    rules: {
      "react-hooks/rules-of-hooks": "error",
      "react-hooks/exhaustive-deps": "error",
    },
  },
  {
    plugins: {
      ccstate: ccstatePlugin,
    },
    rules: {
      "react/react-in-jsx-scope": "off",
      // Moved to oxlint (react plugin) — not in eslint-plugin-oxlint mapping, explicit off required.
      "react/require-render-return": "off",
      // Redundant in TypeScript projects (type system enforces these) and not in oxlint.
      "react/prop-types": "off",
      "react/no-deprecated": "off",
      "ccstate/signal-dollar-suffix": "error",
      "ccstate/no-export-state": "error",
      "ccstate/signal-check-await": "error",
      "ccstate/tsx-in-views": "error",
      "ccstate/test-context-in-hooks": "error",
      // setupPage now always renders the complete Router, including from
      // signal-oriented integration tests.
      "ccstate/setup-page-render": "off",
      "ccstate/no-side-effect-in-render": "error",
      "ccstate/no-new-abort-controller": "error",
      "ccstate/no-create-child-abort-controller": "error",
      "ccstate/no-new-promise": "error",
      "ccstate/no-direct-local-storage": "error",
      "ccstate/no-direct-session-storage": "error",
      "ccstate/no-direct-fetch": "error",
      "ccstate/no-empty-promise-catch": "error",
      "ccstate/no-tap-error": "error",
      "ccstate/no-void-statement": "error",
      "ccstate/no-abort-swallower": "error",
      "ccstate/no-react-class-component": "error",
      "ccstate/prefer-ui-components": "error",
      "ccstate/icon-button-style": "error",
      "ccstate/menu-row-height": "error",
      "ccstate/require-anchor-href": "error",
      "ccstate/require-accept": "error",
      "ccstate/require-client-signal": "error",
      "ccstate/command-async-signal": "error",
      "ccstate/no-command-in-command": "error",
      "ccstate/no-on-rejection": "error",
      "ccstate/no-with-cleanup": "error",
      "ccstate/no-settle": "error",
      "ccstate/no-single-all-settled": "error",
      "ccstate/no-best-effort": "error",
      "ccstate/no-computed-signal": "error",
      "ccstate/no-mutate-computed-input": "error",
      "ccstate/no-state-in-computed": "error",
      "ccstate/no-getter-setter-params": "error",
      "ccstate/no-accessor-escape": "error",
      "ccstate/no-store-in-params": [
        "error",
        {
          // setupRouter is the app-boundary bootstrap function that must bridge
          // the Store instance into React's StoreProvider context system.
          allowedFunctions: ["setupRouter"],
        },
      ],
      "ccstate/no-get-signal": "error",
      "ccstate/no-package-variable": "error",
      "ccstate/computed-const-args-package-scope": "error",
    },
  },
  {
    files: ["src/**/*.{ts,tsx}"],
    ignores: [
      "src/**/__tests__/**",
      "src/**/test/**",
      "src/**/tests/**",
      "src/**/mocks/**",
      "src/**/test-fixtures/**",
      "src/**/*.test.{ts,tsx}",
      "src/**/*.spec.{ts,tsx}",
      "src/**/test-context.{ts,tsx}",
    ],
    rules: {
      "okou/no-abort-signal-in-object-params": "error",
      "ccstate/no-multi-command-in-handler": "error",
    },
  },
  {
    files: ["src/**/*.{ts,tsx}"],
    ignores: ["src/lib/time.ts"],
    rules: {
      "no-restricted-properties": [
        "error",
        {
          object: "Date",
          property: "now",
          message:
            "Use now() from src/lib/time instead of Date.now() so tests can control the platform clock.",
        },
        // Oxlint's no-restricted-globals bans the bare globals; this closes
        // the property-access spellings. Oxlint cannot own this rule because
        // its generated ESLint config would switch off the Date.now entry.
        ...["window", "globalThis"].flatMap((object) => {
          return [
            {
              object,
              property: "ResizeObserver",
              message:
                "ResizeObserver turns layout into a render side effect. Continue the orchestration in the command that causes the change; see docs/app/resize-observer.md.",
            },
            {
              object,
              property: "IntersectionObserver",
              message:
                "IntersectionObserver turns visibility into a render side effect. Orchestrate in setup/commands, use document.visibilitychange, or use pre-rendered media; see docs/react.md and docs/app/resize-observer.md.",
            },
            {
              object,
              property: "MutationObserver",
              message:
                "MutationObserver turns DOM mutations into a render side effect. Continue the orchestration in the command that causes the change; see docs/react.md and docs/app/resize-observer.md.",
            },
            {
              object,
              property: "PerformanceObserver",
              message:
                "PerformanceObserver is not allowed in Platform or @okouai/ui. Measure explicitly at command boundaries or offline; see docs/react.md and docs/app/resize-observer.md.",
            },
          ];
        }),
      ],
    },
  },
  {
    files: ["src/**/*.{ts,tsx}"],
    rules: {
      "no-restricted-globals": [
        "error",
        {
          name: "sessionStorage",
          message:
            "Platform does not persist state in sessionStorage. Carry return state in the URL or keep it in memory.",
        },
      ],
    },
  },
  {
    files: ["**/__tests__/**/*.{ts,tsx}"],
    rules: {
      "ccstate/no-test-delay": "error",
      "ccstate/no-manual-mock-cleanup": "error",
      "ccstate/no-get-by-role-name": "error",
      "ccstate/no-user-clear-tab": "error",
      "ccstate/no-mockapi-raw-async": "error",
      "no-restricted-syntax": [
        "error",
        ...testSyntaxRestrictions,
        {
          selector:
            "CallExpression[callee.name=/^(it|test)$/][arguments.2.type='Literal']",
          message:
            "Do not set test timeout. The default timeout (5000ms) is sufficient — a single test should complete within 500ms. Use event-driven synchronization or setLoop, never handwritten loops with sleep/delay. Find and fix the underlying timing issue instead.",
        },
        {
          selector:
            "CallExpression[callee.name='describe'][arguments.2.type='Literal']",
          message:
            "Do not set test timeout. The default timeout (5000ms) is sufficient — a single test should complete within 500ms. Use event-driven synchronization or setLoop, never handwritten loops with sleep/delay. Find and fix the underlying timing issue instead.",
        },
        {
          selector:
            "CallExpression[callee.name='waitFor'] > ObjectExpression > Property[key.name='timeout']",
          message:
            "Do not set test timeout. The default timeout (5000ms) is sufficient — a single test should complete within 500ms. Use event-driven synchronization or setLoop, never handwritten loops with sleep/delay. Find and fix the underlying timing issue instead.",
        },
        {
          selector: "NewExpression[callee.name='Date'][arguments.length=0]",
          message:
            "Use nowDate() from src/lib/time instead of new Date() so tests can control the platform clock.",
        },
      ],
    },
  },
  {
    files: ["src/**/__tests__/**/*helper*.{ts,tsx}"],
    ignores: ["src/signals/__tests__/test-helpers.ts"],
    rules: {
      "ccstate/test-context-in-hooks": ["error", { allowRegistration: false }],
    },
  },
  {
    files: [
      "src/views/okou-page/__tests__/connectors-account-rename-focus.test.tsx",
    ],
    rules: {
      // This regression exercises native Tab/Shift+Tab focus transfer through
      // the account menu, inline form, and manager. Direct focus would mask it.
      "ccstate/no-user-clear-tab": "off",
    },
  },
  {
    files: [
      "src/**/*.test.{ts,tsx}",
      "src/**/*.spec.{ts,tsx}",
      "src/**/__tests__/**/*.{ts,tsx}",
    ],
    ignores: ["src/signals/__tests__/test-helpers.ts"],
    rules: {
      "ccstate/no-test-after-each": "error",
    },
  },
  {
    files: ["src/mocks/**/*.{ts,tsx}", "src/test/**/*.{ts,tsx}"],
    rules: {
      "no-restricted-syntax": [
        "error",
        {
          selector: "NewExpression[callee.name='Date'][arguments.length=0]",
          message:
            "Use nowDate() from src/lib/time instead of new Date() so tests can control the platform clock.",
        },
      ],
    },
  },
  // Enforce unique route param names in route definitions
  {
    files: ["src/signals/route-paths.ts"],
    rules: {
      "ccstate/no-duplicate-route-param": "error",
    },
  },
  // The PDF download link acquires its object URL when the anchor commits and
  // releases it when the anchor detaches, so its `href` is assigned in the ref
  // callback rather than written in JSX. It is still a real download link.
  {
    files: ["src/views/okou-page/message-pdf-action.tsx"],
    rules: { "ccstate/require-anchor-href": "off" },
  },
  // Allow detach() in signal infrastructure (definition site)
  {
    files: ["src/signals/utils.ts"],
    rules: {},
  },
  // Active transport and lifecycle boundaries are documented in docs/app/platform-ccstate.md.
  {
    files: ["src/lib/resource-fetch.ts"],
    rules: { "ccstate/no-direct-fetch": "off" },
  },
  {
    files: ["src/**/*.{ts,tsx}"],
    ignores: ["src/signals/utils.ts"],
    rules: { "ccstate/no-manual-polling": "error" },
  },
  ...[
    ["src/signals/location.ts", "LocationOverrides"],
    ["src/signals/utils.ts", "PromiseTracker"],
    ["src/signals/log.ts", "LoggerRegistry"],
  ].map(([file, constructor]) => {
    return {
      files: [file],
      rules: {
        "ccstate/no-package-variable": [
          "error",
          { allowedConstructors: [constructor] },
        ],
      },
    };
  }),
  // Allow direct localStorage in the abstraction layer only
  {
    files: ["src/signals/external/local-storage.ts"],
    rules: {
      "ccstate/no-direct-local-storage": "off",
    },
  },
  // Only primitive implementations may construct deferred promises.
  {
    files: ["src/signals/utils.ts", "src/polyfill.ts"],
    rules: {
      "ccstate/no-new-promise": "off",
    },
  },
  // Root lifetimes are created here; callers inherit a parent or use resetSignal().
  {
    files: [
      "src/signals/utils.ts",
      "src/polyfill.ts",
      "src/signals/__tests__/test-helpers.ts",
    ],
    rules: {
      "ccstate/no-new-abort-controller": "off",
    },
  },
  // Ban try statements and raw .then()/.catch() in production source code.
  // - try/catch: use accept() for API errors, useLoadableSet for loading states.
  // - .then/.catch: production code must await and surface state via ccstate
  //   loadables; centralized helpers wrap legitimate Promise primitive usage.
  //   Do not swallow failures with tapError (see docs/app/signals/tapError.md).
  //   onRejection requires explicit review via ccstate/no-on-rejection; see
  //   docs/app/signals/onRejection.md and issue #13535 for the primitive boundary.
  {
    files: ["src/**/*.{ts,tsx}"],
    ignores: [
      "src/**/__tests__/**",
      "src/mocks/**",
      // Infrastructure: utils.ts implements the centralized Promise helpers,
      // so it is exempted from the .then/.catch ban via the override below.
      "src/signals/utils.ts",
    ],
    rules: {
      "no-restricted-syntax": [
        "error",
        {
          selector: "TryStatement",
          message:
            "try statements are not allowed. Use accept() for API errors, useLoadableSet for loading states.",
        },
        ...runtimeSyntaxRestrictions,
        ...intlFormatterRestrictions,
      ],
    },
  },
  // locale-formatters.ts is the single place that constructs Intl formatters.
  {
    files: ["src/signals/locale-formatters.ts"],
    rules: {
      "no-restricted-syntax": [
        "error",
        {
          selector: "TryStatement",
          message:
            "try statements are not allowed. Use accept() for API errors, useLoadableSet for loading states.",
        },
        ...runtimeSyntaxRestrictions,
      ],
    },
  },
  // utils.ts hosts the centralized Promise helpers that wrap try/catch and
  // .then/.catch. Keep the try-statement ban so new try blocks still need
  // explicit per-line opt-out, but allow .then/.catch in the helper bodies.
  {
    files: ["src/signals/utils.ts"],
    rules: {
      "no-restricted-syntax": [
        "error",
        ...networkEventRestrictions,
        {
          selector: "TryStatement",
          message:
            "try statements are not allowed. Use accept() for API errors, useLoadableSet for loading states.",
        },
        {
          selector: "NewExpression[callee.name='Date'][arguments.length=0]",
          message:
            "Use nowDate() from src/lib/time instead of new Date() so tests can control the platform clock.",
        },
      ],
    },
  },
  // Every catch in production source must re-throw cancellation before it does
  // anything else, so an aborted page never reports a failure or persists a
  // fallback. The ignore list matches the try-statement ban above: test and
  // mock code carries no abort contract, and utils.ts implements the
  // centralized helpers (onRejection, settle, tapError) whose whole purpose is
  // to observe a rejection — including an abort — before re-throwing it.
  {
    files: ["src/**/*.{ts,tsx}"],
    ignores: ["src/**/__tests__/**", "src/mocks/**", "src/signals/utils.ts"],
    rules: {
      "ccstate/no-catch-abort": "error",
    },
  },
  // URL.canParse adapts a throwing synchronous native parser, which cannot
  // produce cancellation. Keep other production syntax restrictions here.
  {
    files: ["src/polyfill.ts"],
    rules: {
      "no-restricted-syntax": ["error", ...runtimeSyntaxRestrictions],
      "ccstate/no-catch-abort": "off",
    },
  },
  {
    ignores: [
      ".typecheck/**",
      "dist/**",
      "public/**",
      "vite.config.ts",
      "vitest.config.ts",
      "src/mocks/**",
      "src/__tests__/**/*",
      // Keep the shared recovery clock subject to ccstate/no-test-delay.
      "!src/__tests__/browser-recovery-clock.ts",
      // Asset files — not JS/TS, would cause parse errors when matched by
      // broad file globs in .oxlintrc.json overrides (e.g. src/views/**/*.*)
      "**/*.svg",
      "**/*.png",
      "**/*.webp",
      "**/*.css",
    ],
  },
  ...oxlint.buildFromOxlintConfigFile("./.oxlintrc.json"),
  {
    files: ["src/**/*.{ts,tsx}"],
    rules: {
      "no-restricted-imports": [
        "error",
        {
          paths: [
            ...runtimeImportRestrictions,
            {
              name: "@base-ui/react/dialog",
              message:
                "Use DialogContent from @okouai/ui. The shared dialog owns safe-area bounds, sizing, scrolling, and native focus behavior.",
            },
            {
              name: "@base-ui/react",
              importNames: ["Dialog"],
              message:
                "Use DialogContent from @okouai/ui so dialogs retain their safe-area boundary.",
            },
            {
              name: "@clerk/ui",
              allowTypeImports: true,
              message:
                "Only src/clerk-ui.ts imports the optional UI at runtime; use ensureClerkUiLoaded$ on v1 routes. Other imports must be type-only.",
            },
            {
              name: "react-dom",
              importNames: ["createPortal"],
              message:
                "Portals belong to the @okouai/ui primitives. Render the surface in its layout host, or use sticky to escape a scrollport.",
            },
          ],
          patterns: [
            {
              group: ["@base-ui/react/dialog/*"],
              message:
                "Use the shared DialogContent instead of constructing a dialog viewport in business code.",
            },
          ],
        },
      ],
    },
  },
  {
    files: ["src/clerk-ui.ts"],
    rules: {
      // Only this independent build entry may import the optional UI at runtime.
      "no-restricted-imports": [
        "error",
        { paths: [...runtimeImportRestrictions] },
      ],
    },
  },
  // react/jsx-uses-vars marked JSX identifiers as "used" for ESLint's no-unused-vars.
  // Both no-unused-vars and @typescript-eslint/no-unused-vars are now handled by
  // oxlint, so this rule is no longer needed.
  { rules: { "react/jsx-uses-vars": "off" } },
];
