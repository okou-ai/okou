import { relative } from "node:path";

import { createRule } from "../utils.ts";
import {
  isWaitUntilSource,
  waitUntilVisitors,
  type WaitUntilSites,
} from "../wait-until-policy.ts";

interface Options {
  readonly root: string;
  readonly sites: WaitUntilSites;
}

export const noWaitUntil = createRule<[Options], "newCall" | "stale">({
  name: "no-wait-until",
  defaultOptions: [{ root: "", sites: {} }],
  meta: {
    type: "problem",
    docs: {
      description: "Prevent new waitUntil work in the API",
      requiresTypeChecking: false,
    },
    schema: [
      {
        type: "object",
        properties: {
          root: { type: "string" },
          sites: {
            type: "object",
            additionalProperties: {
              type: "array",
              minItems: 1,
              uniqueItems: true,
              items: { type: "string" },
            },
          },
        },
        required: ["root", "sites"],
        additionalProperties: false,
      },
    ],
    messages: {
      newCall:
        "New waitUntil usage is prohibited. Await the work or use a durable API task and Workflow. See docs/api/api-ccstate.md#waituntil-lint.",
      stale:
        "Remove the obsolete entry '{{key}}' from turbo/wait-until-baseline.json.",
    },
  },
  create(context, [{ root, sites }]) {
    const file = relative(root || context.cwd, context.filename).replaceAll(
      "\\",
      "/",
    );
    if (!isWaitUntilSource(file)) return {};
    const remaining = new Set(sites[file]);
    return {
      ...waitUntilVisitors(context.sourceCode, file, (node, key) => {
        if (!remaining.delete(key))
          context.report({ node, messageId: "newCall" });
      }),
      "Program:exit"(node): void {
        for (const key of remaining) {
          context.report({ node, messageId: "stale", data: { key } });
        }
      },
    };
  },
});
