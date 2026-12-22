import { AST_NODE_TYPES, type TSESTree } from "@typescript-eslint/utils";

import { createRule } from "../utils.ts";

const FACTORIES = new Set(["singleton", "envSingleton", "testOverride"]);

function declaredName(node: TSESTree.CallExpression): string | undefined {
  const { parent } = node;
  if (parent.type !== AST_NODE_TYPES.VariableDeclarator) {
    return undefined;
  }
  if (parent.id.type === AST_NODE_TYPES.Identifier) {
    return parent.id.name;
  }
  // `const { get: getMock, set: setMock } = testOverride(...)`
  const [first] =
    parent.id.type === AST_NODE_TYPES.ObjectPattern ? parent.id.properties : [];
  return first?.type === AST_NODE_TYPES.Property &&
    first.value.type === AST_NODE_TYPES.Identifier
    ? first.value.name
    : undefined;
}

export const noCrossRequestState = createRule<
  [{ readonly allowed: readonly string[] }],
  "crossRequestState"
>({
  name: "no-cross-request-state",
  defaultOptions: [{ allowed: [] }],
  meta: {
    type: "problem",
    docs: {
      description:
        "Disallow module state that outlives one API request unless its owner is listed",
      recommended: true,
    },
    schema: [
      {
        type: "object",
        properties: {
          allowed: { type: "array", items: { type: "string" } },
        },
        required: ["allowed"],
        additionalProperties: false,
      },
    ],
    messages: {
      crossRequestState:
        "Module state outlives one API request. Keep request data in a computed and shared data in the database; only clients, fixed configuration and test controls may be listed in eslint.config.mjs. See docs/api/api-ccstate.md#no-cross-request-state.",
    },
  },
  create(context, [{ allowed }]) {
    return {
      CallExpression(node: TSESTree.CallExpression): void {
        if (
          node.callee.type !== AST_NODE_TYPES.Identifier ||
          !FACTORIES.has(node.callee.name)
        ) {
          return;
        }
        const name = declaredName(node);
        if (name === undefined || !allowed.includes(name)) {
          context.report({ node, messageId: "crossRequestState" });
        }
      },
    };
  },
});
