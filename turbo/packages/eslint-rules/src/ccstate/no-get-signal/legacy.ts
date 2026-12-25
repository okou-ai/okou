import { createHash } from "node:crypto";
import {
  AST_NODE_TYPES,
  type TSESLint,
  type TSESTree,
} from "@typescript-eslint/utils";
import { artifactsReads } from "./artifacts.ts";
import { chatReads } from "./chat.ts";
import { layoutReads } from "./layout.ts";
import { platformReads } from "./platform.ts";
import { workspaceReads } from "./workspace.ts";

// Each domain can shrink independently. Keep empty groups until all reads
// have migrated, then remove the inventory and its consumption together.
export const legacyReads: Readonly<Record<string, readonly string[]>> = {
  ...artifactsReads,
  ...chatReads,
  ...layoutReads,
  ...platformReads,
  ...workspaceReads,
};

// Match the waitUntil inventory pattern. A get call alone has identical tokens
// everywhere, so include its containing statement and named owners. Line moves,
// formatting and comments should not require updating a legacy entry.
export function legacyReadKey(
  source: TSESLint.SourceCode,
  call: TSESTree.CallExpression,
  lifetime: string,
): string {
  const ancestors = source.getAncestors(call);
  const owners: string[] = [];
  let statement: TSESTree.Node = call;
  for (const node of ancestors) {
    if (node.parent?.type === AST_NODE_TYPES.BlockStatement) {
      statement = node;
    }
    if (
      (node.type === AST_NODE_TYPES.VariableDeclarator ||
        node.type === AST_NODE_TYPES.FunctionDeclaration) &&
      node.id?.type === AST_NODE_TYPES.Identifier
    ) {
      owners.push(node.id.name);
    } else if (
      node.type === AST_NODE_TYPES.Property &&
      node.key.type === AST_NODE_TYPES.Identifier
    ) {
      owners.push(node.key.name);
    }
  }
  const tokens = source
    .getTokens(statement)
    .map((token) => token.value)
    .filter(
      (value, index, all) =>
        !(value === "," && [")", "}", "]"].includes(all[index + 1])),
    );
  const digest = createHash("sha256")
    .update(JSON.stringify(tokens))
    .digest("hex")
    .slice(0, 16);
  return `${owners.join("/")} | ${lifetime} | ${digest}`;
}
