import { AST_NODE_TYPES, type TSESTree } from "@typescript-eslint/utils";
import { executableSql } from "../sql-analysis/executable-sql.ts";
import {
  importReference,
  memberName,
  resolveLocalExpression,
  propertyName,
} from "../syntax.ts";
import { createRule } from "../utils.ts";

const write =
  /\b(insert\s+into|update|delete\s+from|merge\s+into|truncate(?:\s+table)?)\s+(?:only\s+)?(?:public\s*\.\s*)?(connectors|connector_permission_grants)\b/giu;

function unchecked(text: string) {
  const sql = executableSql(text, true);
  const writes = [...sql.matchAll(write)];
  return writes.some(([_, verb, table], index) => {
    const start = writes[index]!.index;
    const statement = sql.slice(start, writes[index + 1]?.index).split(";")[0]!;
    const fn =
      table?.toLowerCase() === "connectors"
        ? "connector_mutation"
        : "connector_permission_mutation";
    const flag = verb?.toLowerCase().startsWith("delete") ? "true" : "false";
    return !new RegExp(
      `\\breturning\\b[^;]*\\b${fn}\\s*\\([^,]*,\\s*${flag}\\s*\\)`,
      "iu",
    ).test(statement);
  });
}

function tableName(name: string | null) {
  if (name === "connectors") return "connectors";
  if (
    name === "connectorPermissionGrants" ||
    name === "connector_permission_grants"
  )
    return "connector_permission_grants";
  return null;
}
export const noDirectConnectorWrite = createRule({
  name: "no-direct-connector-write",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description: "Publish built-in account and grant changes in RETURNING",
      requiresTypeChecking: false,
    },
    schema: [],
    messages: {
      directWrite:
        "Publish each changed row with connectorMutation() or connectorPermissionMutation() in RETURNING. Pass true for a deletion.",
    },
  },
  create(context) {
    const { sourceCode } = context;
    if (!/connector/iu.test(sourceCode.text)) return {};
    if (context.filename.endsWith(".sql"))
      return {
        Program(node) {
          if (unchecked(sourceCode.text))
            context.report({ node, messageId: "directWrite" });
        },
      };
    function target(
      expression: TSESTree.Expression,
    ): ReturnType<typeof tableName> {
      const value = resolveLocalExpression(sourceCode, expression);
      if (value.type === AST_NODE_TYPES.Identifier)
        return tableName(
          importReference(sourceCode, value)?.importedName ?? value.name,
        );
      if (value.type === AST_NODE_TYPES.MemberExpression)
        return tableName(memberName(value));
      if (
        value.type === AST_NODE_TYPES.Literal &&
        typeof value.value === "string"
      )
        return tableName(value.value);
      if (
        value.type === AST_NODE_TYPES.CallExpression &&
        value.callee.type === AST_NODE_TYPES.Identifier &&
        value.callee.name === "alias"
      ) {
        const first = value.arguments[0];
        if (first && first.type !== AST_NODE_TYPES.SpreadElement)
          return target(first);
      }
      return null;
    }
    function part(expr: TSESTree.Expression) {
      const table = target(expr);
      if (table) return table;
      const call = /^(connector|connectorPermission)Mutation\((true)?\)$/u.exec(
        sourceCode.getText(expr),
      );
      if (!call) return "?";
      const fn =
        call[1] === "connector"
          ? "connector_mutation"
          : "connector_permission_mutation";
      return `${fn}(row, ${call[2] ?? "false"})`;
    }
    return {
      CallExpression(node) {
        const first = node.arguments[0];
        if (!first || first.type === AST_NODE_TYPES.SpreadElement) return;
        const method =
          node.callee.type === AST_NODE_TYPES.MemberExpression
            ? memberName(node.callee)
            : node.callee.type === AST_NODE_TYPES.Identifier
              ? node.callee.name
              : null;
        if (!method) return;
        if (
          (method === "buildUpdateQuery" ||
            method === "buildDeleteQuery" ||
            method === "buildInsertQuery") &&
          first.type === AST_NODE_TYPES.ObjectExpression
        ) {
          const table = first.properties.find(
            (p) =>
              p.type === AST_NODE_TYPES.Property && propertyName(p) === "table",
          );
          if (table?.type !== AST_NODE_TYPES.Property) return;
          const name = tableName(sourceCode.getText(table.value));
          if (!name) return;
          const required =
            name === "connectors"
              ? "connectorMutation"
              : "connectorPermissionMutation";
          const flag = method === "buildDeleteQuery" ? "true" : "";
          const returning = first.properties.find(
            (p) =>
              p.type === AST_NODE_TYPES.Property &&
              propertyName(p) === "returning",
          );
          if (
            returning?.type !== AST_NODE_TYPES.Property ||
            !sourceCode
              .getText(returning.value)
              .includes(`${required}(${flag})`)
          ) {
            context.report({ node, messageId: "directWrite" });
          }
          return;
        }
        if (
          method === "conditionalInsert" ||
          method === "tokenPublicationConditionalInsert"
        ) {
          const name = target(first);
          const returning = node.arguments.at(-1);
          if (
            name &&
            returning &&
            returning.type !== AST_NODE_TYPES.SpreadElement &&
            !sourceCode
              .getText(resolveLocalExpression(sourceCode, returning))
              .includes(
                name === "connectors"
                  ? "connectorMutation()"
                  : "connectorPermissionMutation()",
              )
          )
            context.report({ node, messageId: "directWrite" });
          return;
        }
        if (method !== "insert" && method !== "update" && method !== "delete")
          return;
        const table = target(first);
        if (!table) return;
        let chain: TSESTree.Node = node;
        while (
          chain.parent &&
          (chain.parent.type === AST_NODE_TYPES.MemberExpression ||
            chain.parent.type === AST_NODE_TYPES.CallExpression)
        )
          chain = chain.parent;
        const fn =
          table === "connectors"
            ? "connectorMutation"
            : "connectorPermissionMutation";
        const required = new RegExp(
          `\\.returning\\s*\\([\\s\\S]*?\\b${fn}\\(${method === "delete" ? "true" : ""}\\)`,
          "u",
        );
        if (!required.test(sourceCode.getText(chain)))
          context.report({ node, messageId: "directWrite" });
      },
      TaggedTemplateExpression(node) {
        const { quasis, expressions } = node.quasi;
        let sql = quasis[0]!.value.raw;
        for (const [i, expr] of expressions.entries())
          sql += part(expr) + quasis[i + 1]!.value.raw;
        if (unchecked(sql)) context.report({ node, messageId: "directWrite" });
      },
      Literal(node) {
        if (typeof node.value === "string" && unchecked(node.value))
          context.report({ node, messageId: "directWrite" });
      },
    };
  },
});
