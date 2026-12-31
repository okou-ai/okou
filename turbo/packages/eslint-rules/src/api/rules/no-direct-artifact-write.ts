import { AST_NODE_TYPES, type TSESTree } from "@typescript-eslint/utils";
import { executableSql } from "../sql-analysis/executable-sql.ts";
import {
  importReference,
  memberName,
  resolveLocalExpression,
} from "../syntax.ts";
import { createRule } from "../utils.ts";

const write =
  /\b(?:insert\s+into|update|delete\s+from|merge\s+into|truncate(?:\s+table)?)\s+(?:only\s+)?(?:public\s*\.\s*)?artifacts\b/giu;

function unchecked(source: string) {
  const sql = executableSql(source, true);
  const writes = [...sql.matchAll(write)];
  return writes.some(({ index }, i) => {
    const statement = sql.slice(index, writes[i + 1]?.index).split(";")[0]!;
    return !/\breturning\b[^;]*\bartifact_mutation\s*\(/iu.test(statement);
  });
}

export const noDirectArtifactWrite = createRule({
  name: "no-direct-artifact-write",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description:
        "Publish every changed artifact row to its owner's directory",
      requiresTypeChecking: false,
    },
    schema: [],
    messages: {
      directWrite:
        "Include artifactMutation() in RETURNING. Hard deletes require artifactMutation(true).",
    },
  },
  create(context) {
    const { sourceCode } = context;
    if (!/artifacts/iu.test(sourceCode.text)) return {};
    if (context.filename.endsWith(".sql")) {
      return {
        Program(node) {
          if (unchecked(sourceCode.text))
            context.report({ node, messageId: "directWrite" });
        },
      };
    }

    function target(expression: TSESTree.Expression): boolean {
      const value = resolveLocalExpression(sourceCode, expression);
      if (value.type === AST_NODE_TYPES.Identifier)
        return (
          (importReference(sourceCode, value)?.importedName ?? value.name) ===
          "artifacts"
        );
      if (value.type === AST_NODE_TYPES.MemberExpression)
        return memberName(value) === "artifacts";
      if (
        value.type === AST_NODE_TYPES.CallExpression &&
        value.callee.type === AST_NODE_TYPES.Identifier &&
        value.callee.name === "alias"
      ) {
        const [first] = value.arguments;
        return (
          !!first &&
          first.type !== AST_NODE_TYPES.SpreadElement &&
          target(first)
        );
      }
      return (
        value.type === AST_NODE_TYPES.Literal && value.value === "artifacts"
      );
    }

    return {
      CallExpression(node) {
        if (node.callee.type !== AST_NODE_TYPES.MemberExpression) return;
        const method = memberName(node.callee);
        if (method !== "insert" && method !== "update" && method !== "delete")
          return;
        const [first] = node.arguments;
        if (
          !first ||
          first.type === AST_NODE_TYPES.SpreadElement ||
          !target(first)
        )
          return;
        let chain: TSESTree.Node = node;
        while (
          chain.parent &&
          (chain.parent.type === AST_NODE_TYPES.MemberExpression ||
            chain.parent.type === AST_NODE_TYPES.CallExpression ||
            chain.parent.type === AST_NODE_TYPES.ConditionalExpression)
        )
          chain = chain.parent;
        const source = sourceCode.getText(chain);
        const required =
          method === "delete"
            ? /\.returning\s*\([\s\S]*?artifactMutation\(true\)/u
            : /\.returning\s*\([\s\S]*?artifactMutation\(\)/u;
        if (required.test(source)) return;
        if (
          method !== "delete" &&
          context.filename.endsWith("artifact-catalog.service.ts") &&
          /\.returning\(publicationResult\(\)\)/u.test(source) &&
          /function publicationResult\(\)\s*\{\s*return\s*\{\s*streamSeq:\s*artifactMutation\(\)/u.test(
            sourceCode.text,
          )
        )
          return;
        context.report({ node, messageId: "directWrite" });
      },
      TaggedTemplateExpression(node) {
        const { quasis, expressions } = node.quasi;
        let sql = quasis[0]!.value.raw;
        for (const [i, expression] of expressions.entries()) {
          sql += target(expression)
            ? "artifacts"
            : sourceCode.getText(expression).startsWith("artifactMutation(")
              ? "artifact_mutation()"
              : "?";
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
