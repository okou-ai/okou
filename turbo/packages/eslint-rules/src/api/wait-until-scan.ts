import { relative } from "node:path";

import { TSESLint } from "@typescript-eslint/utils";
import tseslint from "typescript-eslint";

import { createRule } from "./utils.ts";
import { waitUntilVisitors, type WaitUntilSites } from "./wait-until-policy.ts";

/** Audit source even when inline directives or workspace overrides disable lint. */
export async function scanWaitUntilSources(
  root: string,
  files: readonly string[],
  read: (file: string) => string,
): Promise<WaitUntilSites> {
  const sites: Record<string, string[]> = {};
  const collector = createRule({
    name: "collect-wait-until",
    defaultOptions: [],
    meta: {
      type: "problem",
      docs: {
        description: "Collect API waitUntil sites independently of exemptions",
        requiresTypeChecking: false,
      },
      schema: [],
      messages: {},
    },
    create(context) {
      const file = relative(root, context.filename).replaceAll("\\", "/");
      return waitUntilVisitors(context.sourceCode, file, (_node, key) => {
        (sites[file] ??= []).push(key);
      });
    },
  });
  const eslint = new TSESLint.FlatESLint({
    cwd: root,
    overrideConfigFile: true,
    allowInlineConfig: false,
    overrideConfig: [
      {
        files: ["**/*.{ts,tsx,mts,cts,js,jsx,mjs,cjs}"],
        languageOptions: {
          parser: tseslint.parser,
          parserOptions: { ecmaFeatures: { jsx: true } },
        },
        plugins: { api: { rules: { "collect-wait-until": collector } } },
        rules: { "api/collect-wait-until": "error" },
      },
    ],
  });
  for (const file of files) {
    const [result] = await eslint.lintText(read(file), { filePath: file });
    if (!result || result.messages.length) {
      throw new Error(
        `Cannot scan ${file}: ${result?.messages.map((entry) => entry.message).join(", ") ?? "no result"}`,
      );
    }
  }
  return sites;
}
