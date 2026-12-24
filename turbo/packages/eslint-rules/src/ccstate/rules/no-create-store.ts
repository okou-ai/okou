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

// Invocation handlers can return a callback or enter request/tracing scopes.
// Do not extend their permission to a nested helper or forwarded factory.
function inEntryPoint(node: TSESTree.Node, name: string): boolean {
  for (let scope = node.parent; scope; scope = scope.parent) {
    if (scope.type === AST_NODE_TYPES.FunctionDeclaration) {
      return (
        scope.id?.name === name &&
        (scope.parent.type === AST_NODE_TYPES.Program ||
          scope.parent.type === AST_NODE_TYPES.ExportNamedDeclaration)
      );
    }
    if (
      scope.type === AST_NODE_TYPES.FunctionExpression ||
      (scope.type === AST_NODE_TYPES.ArrowFunctionExpression &&
        scope.parent.type !== AST_NODE_TYPES.CallExpression &&
        scope.parent.type !== AST_NODE_TYPES.ReturnStatement)
    ) {
      return false;
    }
  }
  return false;
}

export default createRule<[{ readonly entryPoint?: string }], "noCreateStore">({
  name: "no-create-store",
  defaultOptions: [{}],
  meta: {
    type: "problem",
    docs: {
      description: "Restrict ccstate Store creation to configured entry points",
      requiresTypeChecking: false,
    },
    schema: [
      {
        type: "object",
        properties: { entryPoint: { type: "string", minLength: 1 } },
        additionalProperties: false,
      },
    ],
    messages: {
      noCreateStore:
        "Only the configured entry point may create a ccstate Store. Use the existing Store through computed/command composition; do not create or forward another Store factory.",
    },
  },
  create(context, [{ entryPoint }]) {
    let foundCreation = false;
    return {
      ImportDeclaration(node: TSESTree.ImportDeclaration) {
        if (node.source.value !== "ccstate" || node.importKind === "type") {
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
            if (importedName !== "createStore") {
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
              const parent = identifier.parent;
              if (
                entryPoint &&
                !foundCreation &&
                !namespace &&
                parent.type === AST_NODE_TYPES.CallExpression &&
                parent.callee === identifier &&
                parent.parent.type === AST_NODE_TYPES.VariableDeclarator &&
                inEntryPoint(parent, entryPoint)
              ) {
                foundCreation = true;
                continue;
              }
              if (
                namespace &&
                parent.type === AST_NODE_TYPES.MemberExpression &&
                parent.object === identifier
              ) {
                const name = memberName(parent);
                if (name !== null && name !== "createStore") {
                  continue;
                }
              }
              context.report({ node: identifier, messageId: "noCreateStore" });
            }
          }
        }
      },
      ExportNamedDeclaration(node: TSESTree.ExportNamedDeclaration) {
        if (node.source?.value !== "ccstate" || node.exportKind === "type") {
          return;
        }
        for (const specifier of node.specifiers) {
          if (
            specifier.exportKind !== "type" &&
            (specifier.local.type === AST_NODE_TYPES.Identifier
              ? specifier.local.name
              : specifier.local.value) === "createStore"
          ) {
            context.report({ node: specifier, messageId: "noCreateStore" });
          }
        }
      },
      ExportAllDeclaration(node: TSESTree.ExportAllDeclaration) {
        if (node.source.value === "ccstate" && node.exportKind !== "type") {
          context.report({ node, messageId: "noCreateStore" });
        }
      },
      ImportExpression(node: TSESTree.ImportExpression) {
        if (
          node.source.type === AST_NODE_TYPES.Literal &&
          node.source.value === "ccstate"
        ) {
          context.report({ node, messageId: "noCreateStore" });
        }
      },
      CallExpression(node: TSESTree.CallExpression) {
        if (
          node.callee.type !== AST_NODE_TYPES.Identifier ||
          node.callee.name !== "require" ||
          node.arguments[0]?.type !== AST_NODE_TYPES.Literal ||
          node.arguments[0].value !== "ccstate"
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
