import { zodConfig } from "@okouai/eslint-rules/zod";
import ccstatePlugin from "@okouai/eslint-rules/ccstate";
import { config, oxlint } from "@okouai/eslint-config/react-internal";

/** @type {import("eslint").Linter.Config} */
export default [
  ...config,
  zodConfig,
  {
    plugins: { ccstate: ccstatePlugin },
    rules: {
      "ccstate/require-anchor-href": "error",
    },
  },
  {
    files: ["src/**/*.{ts,tsx}"],
    ignores: [
      "src/components/ui/tabs.tsx",
      "src/components/ui/segment-control.tsx",
      "src/components/ui/dialog.tsx",
      "src/components/ui/tooltip.tsx",
    ],
    rules: {
      "no-restricted-syntax": [
        "error",
        {
          selector:
            "ImportDeclaration[source.value='react'] ImportSpecifier[imported.name=/^(createContext|useContext)$/]",
          message:
            "Do not create or read React Context in @okouai/ui. Pass explicit props or ccstate signals instead.",
        },
        {
          selector:
            "MemberExpression[object.name='React'][property.name=/^(createContext|useContext)$/]",
          message:
            "Do not create or read React Context in @okouai/ui. Pass explicit props or ccstate signals instead.",
        },
      ],
    },
  },
  // Public package entry points may aggregate implementation modules.
  {
    files: ["src/index.ts"],
    rules: {
      "okou/no-re-export": "off",
    },
  },
  ...oxlint.buildFromOxlintConfigFile("./.oxlintrc.json"),
];
