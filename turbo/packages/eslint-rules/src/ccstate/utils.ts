/**
 * Shared utilities for custom ESLint rules.
 */

import {
  AST_NODE_TYPES,
  ASTUtils,
  ESLintUtils,
  type TSESLint,
  type TSESTree,
} from "@typescript-eslint/utils";

interface RuleDocs {
  description: string;
  recommended?: boolean;
  requiresTypeChecking?: boolean;
}

const SIGNALS_HELPER_GUIDES: Readonly<Record<string, string>> = {
  "no-on-rejection": "onRejection",
  "no-settle": "settle",
  "no-single-all-settled": "settle",
  "no-best-effort": "settle",
};

const CUSTOM_RULE_GUIDES: Readonly<Record<string, string>> = {
  "icon-button-style":
    "https://github.com/okou-ai/okou/blob/main/docs/app/styles.md#action-icons",
  "no-with-cleanup":
    "https://github.com/okou-ai/okou/blob/main/docs/apps/withCleanup.md",
  "no-mutate-computed-input":
    "https://github.com/okou-ai/okou/blob/main/docs/app/platform-ccstate.md#signals-and-commands",
  "no-state-in-computed":
    "https://github.com/okou-ai/okou/blob/main/docs/app/platform-ccstate.md#signals-and-commands",
  "no-get-signal":
    "https://github.com/okou-ai/okou/blob/main/docs/app/platform-ccstate.md#asynchronous-ownership",
  "no-client-in-state":
    "https://github.com/okou-ai/okou/blob/main/docs/app/platform-ccstate.md#pure-reads",
  "no-state-return":
    "https://github.com/okou-ai/okou/blob/main/docs/app/platform-ccstate.md#writable-state-in-function-results",
  "no-multi-command-in-handler":
    "https://github.com/okou-ai/okou/blob/main/docs/react.md#user-or-domain-event-use-a-semantic-command",
};

export const createRule = ESLintUtils.RuleCreator<RuleDocs>((name) => {
  const customGuide = CUSTOM_RULE_GUIDES[name];
  if (customGuide) {
    return customGuide;
  }
  const helperGuide = SIGNALS_HELPER_GUIDES[name];
  if (helperGuide) {
    return `https://github.com/okou-ai/okou/blob/main/docs/app/signals/${helperGuide}.md`;
  }
  return `https://github.com/okou-ai/okou/blob/main/docs/eslint/${name}.md`;
});

export function importedName(specifier: TSESTree.ImportSpecifier) {
  const { imported } = specifier;
  return imported.type === AST_NODE_TYPES.Identifier
    ? imported.name
    : imported.value;
}

export function ccstatePrimitive(
  source: TSESLint.SourceCode,
  { callee }: TSESTree.CallExpression,
) {
  const id =
    callee.type === AST_NODE_TYPES.MemberExpression ? callee.object : callee;
  if (id.type !== AST_NODE_TYPES.Identifier) {
    return null;
  }
  const specifier = ASTUtils.findVariable(source.getScope(id), id)?.defs[0]
    ?.node;
  if (!specifier) {
    return callee.type === AST_NODE_TYPES.Identifier ? callee.name : null;
  }
  if (
    (specifier.type !== AST_NODE_TYPES.ImportSpecifier &&
      specifier.type !== AST_NODE_TYPES.ImportNamespaceSpecifier) ||
    specifier.parent.type !== AST_NODE_TYPES.ImportDeclaration ||
    specifier.parent.source.value !== "ccstate" ||
    specifier.parent.importKind === "type"
  ) {
    return null;
  }
  if (specifier.type === AST_NODE_TYPES.ImportNamespaceSpecifier) {
    return callee.type === AST_NODE_TYPES.MemberExpression
      ? ASTUtils.getPropertyName(callee, source.getScope(callee))
      : null;
  }
  return callee.type === AST_NODE_TYPES.Identifier &&
    specifier.importKind !== "type"
    ? importedName(specifier)
    : null;
}

export function isComputedCallback(
  source: TSESLint.SourceCode,
  node: TSESTree.Node,
) {
  const call = node.parent;
  return (
    ASTUtils.isFunction(node) &&
    call?.type === AST_NODE_TYPES.CallExpression &&
    call.arguments[0] === node &&
    ccstatePrimitive(source, call) === "computed"
  );
}

export interface TypeRefPath {
  name: string;
  path: string[];
}

// Returns the path where one of the named type references was found, or null
// if not found. path=[] means the type is direct; path=["store"] means a
// property like { store: Store } matched.
//
// This checks type annotation text only, not symbol origin. Qualified names
// such as lib.Store are intentionally ignored.
export function findTypeRefPath(
  typeNode: TSESTree.TypeNode,
  names: ReadonlySet<string>,
  path: string[] = [],
  depth = 0,
): TypeRefPath | null {
  if (depth > 6) {
    return null;
  }

  switch (typeNode.type) {
    case AST_NODE_TYPES.TSTypeReference: {
      const { typeName } = typeNode;
      if (
        typeName.type === AST_NODE_TYPES.Identifier &&
        names.has(typeName.name)
      ) {
        return { name: typeName.name, path };
      }
      if (typeNode.typeArguments) {
        for (const arg of typeNode.typeArguments.params) {
          const found = findTypeRefPath(arg, names, path, depth + 1);
          if (found !== null) {
            return found;
          }
        }
      }
      return null;
    }

    case AST_NODE_TYPES.TSUnionType:
    case AST_NODE_TYPES.TSIntersectionType: {
      for (const t of typeNode.types) {
        const found = findTypeRefPath(t, names, path, depth + 1);
        if (found !== null) {
          return found;
        }
      }
      return null;
    }

    case AST_NODE_TYPES.TSArrayType: {
      return findTypeRefPath(typeNode.elementType, names, path, depth + 1);
    }

    case AST_NODE_TYPES.TSTypeLiteral: {
      for (const member of typeNode.members) {
        if (
          member.type === AST_NODE_TYPES.TSPropertySignature &&
          member.typeAnnotation
        ) {
          const propName =
            member.key.type === AST_NODE_TYPES.Identifier
              ? member.key.name
              : "?";
          const found = findTypeRefPath(
            member.typeAnnotation.typeAnnotation,
            names,
            [...path, propName],
            depth + 1,
          );
          if (found !== null) {
            return found;
          }
        }
      }
      return null;
    }

    default: {
      return null;
    }
  }
}
