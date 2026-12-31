import {
  AST_NODE_TYPES,
  ASTUtils,
  type TSESTree,
} from "@typescript-eslint/utils";

import { executableSql } from "../sql-analysis/executable-sql.ts";
import {
  importReference,
  memberName,
  propertyName,
  resolveLocalExpression,
  variableInScope,
} from "../syntax.ts";
import { createRule } from "../utils.ts";

const WRITE =
  /\b(?:(?:INSERT\s+INTO|UPDATE|DELETE\s+FROM|MERGE\s+INTO|TRUNCATE(?:\s+TABLE)?)\s+(?:ONLY\s*\(?\s*)?(?:public\s*\.\s*)?chat_threads\b|(?:public\s*\.\s*)?delete_chat_thread_content\s*\()/giu;
const COPY_FROM =
  /\bCOPY\s+(?:public\s*\.\s*)?chat_threads\b\s*(?:\([^)]*\)\s*)?FROM\b/giu;
const OWNED_DELETE =
  /^DELETE FROM public\.chat_threads WHERE id = owned_thread\.id\s+RETURNING id INTO deleted_id;/u;

// The canonical function and its migration execute this one DELETE after
// locking dependents. Its application entry point is the mutation helper.
function* writeOffsets(source: string, deletionFunction: boolean) {
  if (!/chat_thread/iu.test(source)) return;
  const sql = executableSql(source, true);
  for (const match of sql.matchAll(COPY_FROM)) yield match.index;
  let allowedDelete = false;
  for (const match of sql.matchAll(WRITE)) {
    if (
      deletionFunction &&
      match[0] === "public.delete_chat_thread_content(" &&
      sql.slice(0, match.index).endsWith("CREATE OR REPLACE FUNCTION ")
    ) {
      allowedDelete = true;
      continue;
    }
    if (allowedDelete && OWNED_DELETE.test(sql.slice(match.index))) {
      allowedDelete = false;
      continue;
    }
    yield match.index;
  }
}

function callName(node: TSESTree.CallExpression): string | null {
  const callee = node.callee;
  if (callee.type === AST_NODE_TYPES.Identifier) return callee.name;
  return callee.type === AST_NODE_TYPES.MemberExpression
    ? memberName(callee)
    : null;
}

export const noDirectChatThreadWrite = createRule({
  name: "no-direct-chat-thread-write",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description: "Route chat_threads writes through chatThreadMutation()",
      requiresTypeChecking: false,
    },
    schema: [],
    messages: {
      directWrite:
        "Use chatThreadMutation() from @okouai/db/operations/chat-thread-mutation for chat_threads writes so sidebar changes and events commit together.",
    },
  },
  create(context) {
    const { sourceCode } = context;
    if (!/chat|threads/iu.test(sourceCode.text)) return {};
    if (context.filename.endsWith(".sql")) {
      const deletionFunction =
        /(?:^|\/)packages\/db\/src\/(?:functions\/delete-chat-thread-content|migrations\/(?:1779_strict_thread_deletion_event|1847_owned_artifact_stream))\.sql$/u.test(
          context.filename.replaceAll("\\", "/"),
        );
      return {
        Program() {
          for (const offset of writeOffsets(
            sourceCode.text,
            deletionFunction,
          )) {
            context.report({
              loc: sourceCode.getLocFromIndex(offset),
              messageId: "directWrite",
            });
          }
        },
      };
    }

    function isThread(expression: TSESTree.Expression, depth = 0): boolean {
      if (depth > 8) return false;
      const value = resolveLocalExpression(sourceCode, expression);
      switch (value.type) {
        case AST_NODE_TYPES.Identifier: {
          if (
            (importReference(sourceCode, value)?.importedName ?? value.name) ===
            "chatThreads"
          )
            return true;
          const binding = variableInScope(sourceCode, value)?.defs[0]?.name
            .parent;
          return (
            binding?.type === AST_NODE_TYPES.Property &&
            binding.parent.type === AST_NODE_TYPES.ObjectPattern &&
            propertyName(binding) === "chatThreads"
          );
        }
        case AST_NODE_TYPES.MemberExpression:
          return memberName(value) === "chatThreads";
        case AST_NODE_TYPES.Literal:
          return value.value === "chat_threads";
        case AST_NODE_TYPES.ConditionalExpression:
          return (
            isThread(value.consequent, depth + 1) ||
            isThread(value.alternate, depth + 1)
          );
        case AST_NODE_TYPES.TaggedTemplateExpression:
          return (
            value.quasi.expressions.length === 1 &&
            value.quasi.quasis.every((part) => part.value.raw.trim() === "") &&
            isThread(value.quasi.expressions[0], depth + 1)
          );
        case AST_NODE_TYPES.CallExpression: {
          const first = value.arguments[0];
          return (
            /^(?:alias|pgTable|identifier|raw|getTableName)$/u.test(
              callName(value) ?? "",
            ) &&
            first !== undefined &&
            first.type !== AST_NODE_TYPES.SpreadElement &&
            isThread(first, depth + 1)
          );
        }
        default:
          return false;
      }
    }

    // Preserve known targets even when other fragments of a CTE are dynamic.
    function sqlText(node: TSESTree.Expression): string {
      if (node.type === AST_NODE_TYPES.Literal)
        return typeof node.value === "string" ? node.value : "?";
      if (
        node.type === AST_NODE_TYPES.BinaryExpression &&
        node.operator === "+"
      ) {
        return sqlText(node.left) + sqlText(node.right);
      }
      if (node.type === AST_NODE_TYPES.TemplateLiteral) {
        return node.quasis
          .map((part, index) => {
            const expression = node.expressions[index];
            return (
              (part.value.cooked ?? part.value.raw) +
              (expression ? sqlText(expression) : "")
            );
          })
          .join("");
      }
      if (isThread(node)) return "chat_threads";
      const value = ASTUtils.getStaticValue(
        node,
        sourceCode.getScope(node),
      )?.value;
      return typeof value === "string" ? value : "?";
    }

    function checkSql(
      node:
        TSESTree.Literal | TSESTree.TemplateLiteral | TSESTree.BinaryExpression,
    ) {
      if (
        (node.type === AST_NODE_TYPES.BinaryExpression &&
          node.operator !== "+") ||
        (node.parent.type === AST_NODE_TYPES.BinaryExpression &&
          node.parent.operator === "+") ||
        node.parent.type === AST_NODE_TYPES.TemplateLiteral
      )
        return;
      if (!writeOffsets(sqlText(node), false).next().done) {
        context.report({ node, messageId: "directWrite" });
      }
    }

    return {
      CallExpression(node) {
        const first = node.arguments[0];
        if (!first || first.type === AST_NODE_TYPES.SpreadElement) return;
        const name =
          node.callee.type === AST_NODE_TYPES.Identifier
            ? (importReference(sourceCode, node.callee)?.importedName ??
              node.callee.name)
            : (callName(node) ?? "");
        // Include generic table-first builders such as copyInsertSql().
        if (
          /^(?:insert|update|delete|truncate|\w*(?:Insert|Update|Delete)Sql)$/iu.test(
            name,
          ) &&
          isThread(first)
        ) {
          context.report({ node, messageId: "directWrite" });
        }
      },
      ObjectExpression(node) {
        // PgDialect.build*Query and deferred write plans pass the target
        // separately from the executor that eventually performs the write.
        const properties = node.properties.filter(
          (property) => property.type === AST_NODE_TYPES.Property,
        );
        if (
          !properties.some((property) =>
            ["set", "values"].includes(propertyName(property) ?? ""),
          ) &&
          !(
            node.parent.type === AST_NODE_TYPES.CallExpression &&
            /^build(?:Insert|Update|Delete)Query$/u.test(
              callName(node.parent) ?? "",
            )
          )
        )
          return;
        for (const property of properties) {
          if (propertyName(property) === "table" && isThread(property.value)) {
            context.report({ node: property, messageId: "directWrite" });
          }
        }
      },
      Literal: checkSql,
      TemplateLiteral: checkSql,
      BinaryExpression: checkSql,
    };
  },
});
