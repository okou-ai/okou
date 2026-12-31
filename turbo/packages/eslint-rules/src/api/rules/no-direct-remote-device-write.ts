import { AST_NODE_TYPES, type TSESTree } from "@typescript-eslint/utils";
import { executableSql } from "../sql-analysis/executable-sql.ts";
import {
  importReference,
  memberName,
  propertyName,
  resolveLocalExpression,
} from "../syntax.ts";
import { createRule } from "../utils.ts";

const runtime = new Set([
  "status",
  "updatedAt",
  "sessionValidatedAt",
  "personalSkills",
  "personalSkillsHash",
  "personalSkillsRevision",
  "personalSkillsSyncedAt",
]);
const write =
  /\b(?:insert\s+into|update|delete\s+from|merge\s+into|truncate(?:\s+table)?)\s+(?:only\s+)?(?:public\s*\.\s*)?computer_use_hosts\b/giu;

function unchecked(source: string, migration = false) {
  const sql = executableSql(source, true);
  for (const match of sql.matchAll(write)) {
    if (!/^update\b/iu.test(match[0])) return true;
    const tail = sql.slice(match.index + match[0].length);
    // A SQL backfill must publish the actual updated host in this statement.
    // Application writes still belong to the mutation commands.
    if (
      migration &&
      /^\s*set\s+[^;]*?\breturning\s+public\.remote_device_mutation\s*\(\s*computer_use_hosts\s*,\s*false\s*\)\s*;/iu.test(
        tail,
      )
    )
      continue;
    const assignments = /^\s*set\s+([^;]+?)\s+(?:where|from)\b/iu.exec(
      tail,
    )?.[1];
    if (
      !assignments ||
      !assignments.split(",").every((part) => {
        return /^\s*(?:access_allowed|access_expires_at|control_revocation|network_revocation)\s*=/iu.test(
          part,
        );
      })
    )
      return true;
  }
  return false;
}

export const noDirectRemoteDeviceWrite = createRule({
  name: "no-direct-remote-device-write",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description:
        "Keep owned device directory writes and their publication in one module",
      requiresTypeChecking: false,
    },
    schema: [],
    messages: {
      directWrite:
        "Use the remote-device-mutation commands for directory writes. Publish the affected row in RETURNING.",
    },
  },
  create(context) {
    const { sourceCode } = context;
    if (!/computer_?use_?hosts/iu.test(sourceCode.text)) return {};
    if (context.filename.endsWith(".sql")) {
      return {
        Program(node) {
          if (
            unchecked(
              sourceCode.text,
              context.filename.includes("/db/src/migrations/"),
            )
          )
            context.report({ node, messageId: "directWrite" });
        },
      };
    }
    const owner = context.filename.endsWith(
      "/apps/api/src/signals/services/remote-device-mutation.ts",
    );
    function target(expression: TSESTree.Expression): boolean {
      const value = resolveLocalExpression(sourceCode, expression);
      if (value.type === AST_NODE_TYPES.Identifier) {
        return (
          (importReference(sourceCode, value)?.importedName ?? value.name) ===
          "computerUseHosts"
        );
      }
      if (value.type === AST_NODE_TYPES.MemberExpression)
        return memberName(value) === "computerUseHosts";
      if (
        value.type === AST_NODE_TYPES.CallExpression &&
        value.callee.type === AST_NODE_TYPES.Identifier &&
        value.callee.name === "alias"
      ) {
        const first = value.arguments[0];
        return (
          !!first &&
          first.type !== AST_NODE_TYPES.SpreadElement &&
          target(first)
        );
      }
      return (
        value.type === AST_NODE_TYPES.Literal &&
        value.value === "computer_use_hosts"
      );
    }
    function runtimeOnly(node: TSESTree.CallExpression) {
      const set = node.parent;
      if (
        set.type !== AST_NODE_TYPES.MemberExpression ||
        memberName(set) !== "set" ||
        set.parent.type !== AST_NODE_TYPES.CallExpression
      )
        return false;
      const values = set.parent.arguments[0];
      return (
        values?.type === AST_NODE_TYPES.ObjectExpression &&
        values.properties.every((field) => {
          return (
            field.type === AST_NODE_TYPES.Property &&
            runtime.has(propertyName(field) ?? "")
          );
        })
      );
    }
    return {
      CallExpression(node) {
        if (node.callee.type !== AST_NODE_TYPES.MemberExpression) return;
        const method = memberName(node.callee);
        if (method !== "insert" && method !== "delete" && method !== "update")
          return;
        const first = node.arguments[0];
        if (
          !first ||
          first.type === AST_NODE_TYPES.SpreadElement ||
          !target(first)
        )
          return;
        if (method === "update" && runtimeOnly(node)) return;
        if (owner) {
          let chain: TSESTree.Node = node;
          while (
            chain.parent &&
            (chain.parent.type === AST_NODE_TYPES.CallExpression ||
              chain.parent.type === AST_NODE_TYPES.MemberExpression)
          )
            chain = chain.parent;
          const required =
            method === "delete"
              ? /\.returning\([\s\S]*?remoteDeviceMutation\(true\)/u
              : /\.returning\([\s\S]*?remoteDeviceMutation\(\)/u;
          if (required.test(sourceCode.getText(chain))) return;
        }
        context.report({ node, messageId: "directWrite" });
      },
      TaggedTemplateExpression(node) {
        const { quasis, expressions } = node.quasi;
        let sql = quasis[0]!.value.raw;
        for (const [i, expression] of expressions.entries()) {
          sql += target(expression) ? "computer_use_hosts" : "?";
          sql += quasis[i + 1]!.value.raw;
        }
        if (unchecked(sql)) context.report({ node, messageId: "directWrite" });
      },
      Literal(node) {
        if (typeof node.value === "string" && unchecked(node.value))
          context.report({ node, messageId: "directWrite" });
      },
    };
  },
});
