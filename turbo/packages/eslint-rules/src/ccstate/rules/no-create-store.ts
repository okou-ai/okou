import path from "node:path";
import {
  AST_NODE_TYPES,
  ASTUtils,
  type TSESTree,
} from "@typescript-eslint/utils";
import { createRule } from "../utils.ts";

function memberName(node: TSESTree.MemberExpression): string | null {
  if (!node.computed && node.property.type === AST_NODE_TYPES.Identifier) {
    return node.property.name;
  }
  if (
    node.computed &&
    node.property.type === AST_NODE_TYPES.Literal &&
    typeof node.property.value === "string"
  ) {
    return node.property.value;
  }
  return null;
}

function isTypeQuery(node: TSESTree.Node): boolean {
  let parent = node.parent;
  while (parent?.type === AST_NODE_TYPES.TSQualifiedName) {
    parent = parent.parent;
  }
  return parent?.type === AST_NODE_TYPES.TSTypeQuery;
}

// An RPC handler creates a new Store on every invocation. Permit only the
// command bindings at the configured entry points, never a forwarded factory.
function isRpcBinding(
  identifier: TSESTree.Identifier | TSESTree.JSXIdentifier,
  handlers: readonly string[],
): boolean {
  const call = identifier.parent;
  if (
    call.type !== AST_NODE_TYPES.CallExpression ||
    call.callee !== identifier ||
    call.arguments.length !== 1 ||
    call.parent.type !== AST_NODE_TYPES.VariableDeclarator ||
    call.parent.parent.parent.type !== AST_NODE_TYPES.Program
  ) {
    return false;
  }
  const [handler] = call.arguments;
  return (
    handler?.type === AST_NODE_TYPES.Identifier &&
    handlers.includes(handler.name)
  );
}

export default createRule<
  [{ readonly rpcHandlers: readonly string[] }],
  "noCreateStore"
>({
  name: "no-create-store",
  defaultOptions: [{ rpcHandlers: [] }],
  meta: {
    type: "problem",
    docs: {
      description: "Restrict ccstate Store creation to configured entry points",
      requiresTypeChecking: false,
    },
    schema: [
      {
        type: "object",
        properties: {
          rpcHandlers: { type: "array", items: { type: "string" } },
        },
        required: ["rpcHandlers"],
        additionalProperties: false,
      },
    ],
    messages: {
      noCreateStore:
        "Only the configured entry point may create a ccstate Store. Use the existing Store through computed/command composition; do not create or forward another Store factory.",
    },
  },
  create(context, [{ rpcHandlers }]) {
    function storeFactory(source: string) {
      if (source === "ccstate") {
        return "createStore";
      }
      const resolved = source.startsWith(".")
        ? path.resolve(path.dirname(context.filename), source)
        : source;
      return /(?:^|\/)signals\/context\/route(?:\.[cm]?[jt]s)?$/u.test(
        resolved.replaceAll("\\", "/"),
      )
        ? "rpcSignalHandler"
        : null;
    }

    return {
      ImportDeclaration(node: TSESTree.ImportDeclaration) {
        const factory = storeFactory(node.source.value);
        if (!factory || node.importKind === "type") {
          return;
        }
        for (const specifier of node.specifiers) {
          const namespace =
            specifier.type === AST_NODE_TYPES.ImportNamespaceSpecifier;
          if (!namespace) {
            if (
              specifier.type !== AST_NODE_TYPES.ImportSpecifier ||
              specifier.importKind === "type"
            ) {
              continue;
            }
            const importedName =
              specifier.imported.type === AST_NODE_TYPES.Identifier
                ? specifier.imported.name
                : specifier.imported.value;
            if (importedName !== factory) {
              continue;
            }
          }
          for (const variable of context.sourceCode.getDeclaredVariables(
            specifier,
          )) {
            for (const reference of variable.references) {
              if (!reference.isValueReference || !reference.isRead()) {
                continue;
              }
              const identifier = reference.identifier;
              if (isTypeQuery(identifier)) {
                continue;
              }
              if (
                !namespace &&
                factory === "rpcSignalHandler" &&
                isRpcBinding(identifier, rpcHandlers)
              ) {
                continue;
              }
              const parent = identifier.parent;
              if (
                namespace &&
                parent.type === AST_NODE_TYPES.MemberExpression &&
                parent.object === identifier
              ) {
                const name = memberName(parent);
                if (name !== null && name !== factory) {
                  continue;
                }
              }
              context.report({ node: identifier, messageId: "noCreateStore" });
            }
          }
        }
      },
      ExportNamedDeclaration(node: TSESTree.ExportNamedDeclaration) {
        const factory = node.source && storeFactory(node.source.value);
        if (!factory || node.exportKind === "type") {
          return;
        }
        for (const specifier of node.specifiers) {
          if (
            specifier.exportKind !== "type" &&
            (specifier.local.type === AST_NODE_TYPES.Identifier
              ? specifier.local.name
              : specifier.local.value) === factory
          ) {
            context.report({ node: specifier, messageId: "noCreateStore" });
          }
        }
      },
      ExportAllDeclaration(node: TSESTree.ExportAllDeclaration) {
        if (storeFactory(node.source.value) && node.exportKind !== "type") {
          context.report({ node, messageId: "noCreateStore" });
        }
      },
      ImportExpression(node: TSESTree.ImportExpression) {
        if (
          node.source.type === AST_NODE_TYPES.Literal &&
          typeof node.source.value === "string" &&
          storeFactory(node.source.value)
        ) {
          context.report({ node, messageId: "noCreateStore" });
        }
      },
      CallExpression(node: TSESTree.CallExpression) {
        if (
          node.callee.type !== AST_NODE_TYPES.Identifier ||
          node.callee.name !== "require" ||
          node.arguments[0]?.type !== AST_NODE_TYPES.Literal ||
          typeof node.arguments[0].value !== "string" ||
          !storeFactory(node.arguments[0].value)
        ) {
          return;
        }
        const variable = ASTUtils.findVariable(
          context.sourceCode.getScope(node),
          node.callee,
        );
        if (!variable || variable.defs.length === 0) {
          context.report({ node, messageId: "noCreateStore" });
        }
      },
    };
  },
});
