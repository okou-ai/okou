// Use ESLint's resolved references for both local and imported signals. This
// keeps the check syntax-only and distinguishes shadowed or renamed bindings.
import { posix as path } from "node:path";
import {
  AST_NODE_TYPES,
  ASTUtils,
  type TSESLint,
  type TSESTree,
} from "@typescript-eslint/utils";
import { createRule } from "../utils.ts";

function typeNodeMentionsAbortSignal(typeNode: TSESTree.TypeNode): boolean {
  if (typeNode.type === AST_NODE_TYPES.TSTypeReference) {
    const typeName = typeNode.typeName;
    if (
      typeName.type === AST_NODE_TYPES.Identifier &&
      typeName.name === "AbortSignal"
    ) {
      return true;
    }
    if (typeNode.typeArguments) {
      for (const arg of typeNode.typeArguments.params) {
        if (typeNodeMentionsAbortSignal(arg)) {
          return true;
        }
      }
    }
    return false;
  }
  if (typeNode.type === AST_NODE_TYPES.TSUnionType) {
    return typeNode.types.some(typeNodeMentionsAbortSignal);
  }
  if (typeNode.type === AST_NODE_TYPES.TSIntersectionType) {
    return typeNode.types.some(typeNodeMentionsAbortSignal);
  }
  return false;
}

function initMentionsAbortController(init: TSESTree.Expression): boolean {
  if (init.type === AST_NODE_TYPES.NewExpression) {
    const callee = init.callee;
    if (
      callee.type === AST_NODE_TYPES.Identifier &&
      callee.name === "AbortController"
    ) {
      return true;
    }
  }
  if (init.type === AST_NODE_TYPES.MemberExpression) {
    return initMentionsAbortController(init.object);
  }
  return false;
}

function importedName(specifier: TSESTree.ImportSpecifier) {
  const { imported } = specifier;
  return imported.type === AST_NODE_TYPES.Identifier
    ? imported.name
    : imported.value;
}

function ccstatePrimitive(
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

function isSignalDeclaration(
  source: TSESLint.SourceCode,
  node: TSESTree.VariableDeclarator,
): boolean {
  const call = node.init;
  if (
    node.id.type !== AST_NODE_TYPES.Identifier ||
    call?.type !== AST_NODE_TYPES.CallExpression
  ) {
    return false;
  }
  const hasSignal =
    call.typeArguments?.params.some(typeNodeMentionsAbortSignal) ||
    call.arguments.some(
      (arg) =>
        arg.type !== AST_NODE_TYPES.SpreadElement &&
        initMentionsAbortController(arg),
    );
  if (!hasSignal) {
    return false;
  }
  const primitive = ccstatePrimitive(source, call);
  return primitive === "state" || primitive === "computed";
}

function importedLifetime(filename: string, root: string, source: string) {
  // Resolve relative imports against the importer. A sibling feature or an
  // unrelated package can also have a module named page-signal.
  const resolved = source.startsWith(".")
    ? path.resolve(path.dirname(filename), source)
    : source.replace(
        /^(?:(?:@|~|src|\/src)\/signals|[@#]signals)\//u,
        `${root}/`,
      );
  const module = resolved.replace(/\.[cm]?[jt]s$/u, "");
  if (module === `${root}/page-signal`) {
    return "pageSignal$";
  }
  if (module === `${root}/root-signal`) {
    return "rootSignal$";
  }
  return null;
}

function outerExpression(node: TSESTree.Expression): TSESTree.Expression {
  let current = node;
  while (
    current.parent.type === AST_NODE_TYPES.TSAsExpression ||
    current.parent.type === AST_NODE_TYPES.TSNonNullExpression ||
    current.parent.type === AST_NODE_TYPES.TSSatisfiesExpression ||
    current.parent.type === AST_NODE_TYPES.TSTypeAssertion ||
    current.parent.type === AST_NODE_TYPES.ChainExpression
  ) {
    current = current.parent;
  }
  return current;
}

function isGetter(source: TSESLint.SourceCode, callee: TSESTree.Identifier) {
  if (callee.name === "get") {
    return true;
  }
  // command(({ get: read }) => ...) and computed(read => ...) both occur in
  // Platform. Resolve the parameter so an inner function can shadow it.
  const definition = ASTUtils.findVariable(source.getScope(callee), callee)
    ?.defs[0];
  if (definition?.type !== "Parameter") {
    return false;
  }
  const callback = definition.node;
  const owner = callback.parent;
  if (
    owner.type !== AST_NODE_TYPES.CallExpression ||
    owner.arguments[0] !== callback
  ) {
    return false;
  }
  const primitive = ccstatePrimitive(source, owner);
  if (primitive === "computed") {
    return callback.params[0] === definition.name;
  }
  const property = definition.name.parent;
  return (
    primitive === "command" &&
    property.type === AST_NODE_TYPES.Property &&
    property.parent === callback.params[0] &&
    property.value === definition.name &&
    ASTUtils.getPropertyName(property) === "get"
  );
}

function getRead(
  source: TSESLint.SourceCode,
  id: TSESTree.Identifier,
  namespaceExport?: string,
) {
  let arg = outerExpression(id);
  if (namespaceExport) {
    const member = arg.parent;
    if (
      member.type !== AST_NODE_TYPES.MemberExpression ||
      member.object !== arg ||
      ASTUtils.getPropertyName(member, source.getScope(member)) !==
        namespaceExport
    ) {
      return null;
    }
    arg = outerExpression(member);
  }
  const call = arg.parent;
  return call.type === AST_NODE_TYPES.CallExpression &&
    call.arguments[0] === arg &&
    call.callee.type === AST_NODE_TYPES.Identifier &&
    isGetter(source, call.callee)
    ? call
    : null;
}

export default createRule({
  name: "no-get-signal",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description: "Require callers to pass the owning AbortSignal explicitly",
      recommended: true,
      requiresTypeChecking: false,
    },
    schema: [],
    messages: {
      noGetSignal:
        "Pass the owner's AbortSignal as the final argument instead of reading it from state. See docs/app/platform-ccstate.md#asynchronous-ownership.",
    },
  },
  create(context) {
    const filename = path.resolve("/", context.filename.replaceAll("\\", "/"));
    const signalsRoot = /^(.*\/src\/signals)\//u.exec(filename)?.[1];

    function checkReads(
      declaration:
        | TSESTree.VariableDeclarator
        | TSESTree.ImportSpecifier
        | TSESTree.ImportNamespaceSpecifier,
      namespaceExport?: string,
    ) {
      for (const variable of context.sourceCode.getDeclaredVariables(
        declaration,
      )) {
        for (const reference of variable.references) {
          if (
            reference.identifier.type !== AST_NODE_TYPES.Identifier ||
            !reference.isValueReference ||
            !reference.isRead()
          ) {
            continue;
          }
          const call = getRead(
            context.sourceCode,
            reference.identifier,
            namespaceExport,
          );
          if (call) {
            context.report({ node: call, messageId: "noGetSignal" });
          }
        }
      }
    }

    return {
      VariableDeclarator(node) {
        if (isSignalDeclaration(context.sourceCode, node)) {
          checkReads(node);
        }
      },
      ImportDeclaration(node) {
        if (!signalsRoot || node.importKind === "type") {
          return;
        }
        const lifetime = importedLifetime(
          filename,
          signalsRoot,
          node.source.value,
        );
        if (!lifetime) {
          return;
        }
        for (const specifier of node.specifiers) {
          if (specifier.type === AST_NODE_TYPES.ImportNamespaceSpecifier) {
            checkReads(specifier, lifetime);
          } else if (
            specifier.type === AST_NODE_TYPES.ImportSpecifier &&
            specifier.importKind !== "type" &&
            importedName(specifier) === lifetime
          ) {
            checkReads(specifier);
          }
        }
      },
    };
  },
});
