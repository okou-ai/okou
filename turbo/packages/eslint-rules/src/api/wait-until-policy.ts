import { createHash } from "node:crypto";

import {
  AST_NODE_TYPES,
  ASTUtils,
  type TSESLint,
  type TSESTree,
} from "@typescript-eslint/utils";

import { calledReference, callOwner, methodName } from "./call-site.ts";
import { isTestModule } from "./test-boundary.ts";

export type WaitUntilSites = Readonly<Record<string, readonly string[]>>;

export function isWaitUntilSource(file: string): boolean {
  return (
    /\.(?:[cm]?[jt]s|[jt]sx)$/u.test(file) &&
    !/\.d\.[cm]?ts$/u.test(file) &&
    !isTestModule(file)
  );
}

// The owner and task make removals reviewable. The tokens distinguish different
// work under the same task name without pinning line numbers or comments.
function siteKey(source: TSESLint.SourceCode, node: TSESTree.Node): string {
  const first =
    node.type === AST_NODE_TYPES.CallExpression ? node.arguments[0] : undefined;
  const task =
    first?.type === AST_NODE_TYPES.Literal && typeof first.value === "string"
      ? first.value
      : "waitUntil";
  // A formatter may add a trailing comma when it wraps a call or an object.
  const tokens = source
    .getTokens(node)
    .map((token) => token.value)
    .filter(
      (value, index, all) =>
        !(value === "," && [")", "}"].includes(all[index + 1])),
    );
  const digest = createHash("sha256")
    .update(JSON.stringify(tokens))
    .digest("hex")
    .slice(0, 16);
  return `${callOwner(node)} | ${task} | ${digest}`;
}

export function waitUntilVisitors(
  source: TSESLint.SourceCode,
  file: string,
  visit: (node: TSESTree.Node, key: string) => void,
): TSESLint.RuleListener {
  // Match the entire runInvocation and publishEnqueuedNormalSend$ command,
  // including its arguments. No general-purpose scheduler is allowed.
  let webChatRegistered = false;
  function report(node: TSESTree.Node): void {
    const key = siteKey(source, node);
    if (
      !webChatRegistered &&
      file === "src/signals/services/chat-events.command.ts" &&
      key === "publishPreparedNormalSend$ | waitUntil | 76f2bb8a68022a5d"
    ) {
      webChatRegistered = true;
      return;
    }
    visit(node, key);
  }

  function runtimeHandle(node: TSESTree.Node | null): boolean {
    if (node?.type === AST_NODE_TYPES.CallExpression)
      return (
        node.callee.type === AST_NODE_TYPES.Identifier &&
        node.callee.name === "currentRequestRuntime"
      );
    const name =
      node?.type === AST_NODE_TYPES.Identifier
        ? node.name
        : node?.type === AST_NODE_TYPES.MemberExpression
          ? methodName(node, source)
          : undefined;
    return /^(?:ctx|context|runtime|executionCtx|executionContext)$/u.test(
      name ?? "",
    );
  }

  function checkUse(
    node: TSESTree.Identifier | TSESTree.MemberExpression,
  ): void {
    let ref: TSESTree.Node = node;
    while (
      ref.parent &&
      [
        AST_NODE_TYPES.ChainExpression,
        AST_NODE_TYPES.TSNonNullExpression,
        AST_NODE_TYPES.TSAsExpression,
        AST_NODE_TYPES.TSTypeAssertion,
        AST_NODE_TYPES.TSSatisfiesExpression,
      ].includes(ref.parent.type)
    )
      ref = ref.parent;
    const parent = ref.parent;
    if (
      parent?.type === AST_NODE_TYPES.CallExpression &&
      parent.callee === ref
    ) {
      report(parent);
      return;
    }
    if (
      (parent?.type === AST_NODE_TYPES.MemberExpression &&
        parent.object === ref &&
        ["bind", "call", "apply"].includes(methodName(parent, source) ?? "")) ||
      (parent?.type === AST_NODE_TYPES.VariableDeclarator &&
        parent.init === ref &&
        parent.id.type === AST_NODE_TYPES.Identifier &&
        calledReference(parent.id, source))
    ) {
      report(ref);
      return;
    }

    // A helper or a runtime method passed on as a value evades a call-only
    // check. Do not reject unrelated data such as a retry timestamp.
    if (node.type === AST_NODE_TYPES.Identifier) {
      const scope = source.getScope(node);
      if (
        scope.references.some(
          (reference) => reference.identifier === node && reference.isRead(),
        ) &&
        ASTUtils.findVariable(scope, node.name)?.defs.some(
          (def) => def.type === "ImportBinding",
        )
      )
        report(ref);
    } else if (runtimeHandle(node.object)) report(ref);
  }

  return {
    Identifier(node): void {
      if (node.name === "waitUntil") checkUse(node);
    },
    MemberExpression(node): void {
      if (methodName(node, source) === "waitUntil") checkUse(node);
    },
    ImportSpecifier(node): void {
      const name =
        node.imported.type === AST_NODE_TYPES.Identifier
          ? node.imported.name
          : node.imported.value;
      if (
        name === "waitUntil" &&
        node.local.name !== name &&
        node.importKind !== "type" &&
        node.parent.type === AST_NODE_TYPES.ImportDeclaration &&
        node.parent.importKind !== "type"
      )
        report(node);
    },
    ExportSpecifier(node): void {
      const name =
        node.local.type === AST_NODE_TYPES.Identifier
          ? node.local.name
          : node.local.value;
      if (
        name === "waitUntil" &&
        node.exportKind !== "type" &&
        node.parent.exportKind !== "type"
      )
        report(node);
    },
    Property(node): void {
      if (
        node.parent.type !== AST_NODE_TYPES.ObjectPattern ||
        ASTUtils.getPropertyName(node, source.getScope(node)) !== "waitUntil"
      )
        return;
      const binding =
        node.value.type === AST_NODE_TYPES.AssignmentPattern
          ? node.value.left
          : node.value;
      const pattern = node.parent.parent;
      if (
        binding.type === AST_NODE_TYPES.Identifier &&
        binding.name !== "waitUntil" &&
        (calledReference(binding, source) ||
          (pattern.type === AST_NODE_TYPES.VariableDeclarator &&
            runtimeHandle(pattern.init)))
      )
        report(node);
    },
  };
}
