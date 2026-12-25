import {
  AST_NODE_TYPES,
  ASTUtils,
  type TSESLint,
  type TSESTree,
} from "@typescript-eslint/utils";
import { legacyCallsForFile } from "../single-all-settled-inventory.ts";
import { createRule } from "../utils.ts";

function unwrap(node: TSESTree.Node): TSESTree.Node {
  switch (node.type) {
    case AST_NODE_TYPES.ChainExpression:
    case AST_NODE_TYPES.TSAsExpression:
    case AST_NODE_TYPES.TSInstantiationExpression:
    case AST_NODE_TYPES.TSNonNullExpression:
    case AST_NODE_TYPES.TSSatisfiesExpression:
    case AST_NODE_TYPES.TSTypeAssertion:
      return unwrap(node.expression);
    case AST_NODE_TYPES.SequenceExpression:
      return unwrap(node.expressions[node.expressions.length - 1]);
    default:
      return node;
  }
}

type Target = "global" | "Promise" | "allSettled" | "call" | "apply" | "bind";
const GLOBAL_OBJECTS = new Set(["globalThis", "window", "self", "global"]);

function member(
  base: Target | undefined,
  name: string | null,
): Target | undefined {
  if (base === "global" && name && GLOBAL_OBJECTS.has(name)) return "global";
  if (base === "global" && name === "Promise") return "Promise";
  if (base === "Promise" && name === "allSettled") return "allSettled";
  if (
    base === "allSettled" &&
    (name === "call" || name === "apply" || name === "bind")
  ) {
    return name;
  }
  return undefined;
}

export default createRule({
  name: "no-single-all-settled",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description: "Disallow Promise.allSettled for a single operation",
      recommended: true,
      requiresTypeChecking: false,
    },
    schema: [],
    messages: {
      singleOperation:
        "Await the operation directly so failures and AbortError propagate. Reserve Promise.allSettled for independent operations. See docs/app/signals/settle.md.",
    },
  },
  create(context) {
    const source = context.sourceCode;
    const consumeLegacy = legacyCallsForFile(context.filename);
    const aliases = new Map<TSESLint.Scope.Variable, Target | undefined>();

    function property(node: TSESTree.MemberExpression | TSESTree.Property) {
      return ASTUtils.getPropertyName(node, source.getScope(node));
    }

    function target(expression: TSESTree.Node): Target | undefined {
      const node = unwrap(expression);
      if (node.type === AST_NODE_TYPES.MemberExpression) {
        return member(target(node.object), property(node));
      }
      if (node.type === AST_NODE_TYPES.CallExpression) {
        return node.arguments.length === 1 && target(node.callee) === "bind"
          ? "allSettled"
          : undefined;
      }
      if (node.type !== AST_NODE_TYPES.Identifier) return undefined;
      const variable = ASTUtils.findVariable(source.getScope(node), node);
      if (!variable?.defs.length) {
        if (node.name === "Promise") return "Promise";
        return GLOBAL_OBJECTS.has(node.name) ? "global" : undefined;
      }

      // Follow single-write aliases by binding, including renamed destructuring.
      if (variable.defs[0].type !== "Variable") return undefined;
      if (aliases.has(variable)) return aliases.get(variable);
      aliases.set(variable, undefined); // Break alias cycles.
      const writes = variable.references.filter((ref) => ref.isWrite());
      const write = writes[0];
      if (writes.length !== 1 || !write.writeExpr) return undefined;
      const keys: (string | null)[] = [];
      let parent: TSESTree.Node = write.identifier.parent;
      while (
        parent.type === AST_NODE_TYPES.Property &&
        parent.parent.type === AST_NODE_TYPES.ObjectPattern
      ) {
        keys.unshift(property(parent));
        const pattern = parent.parent;
        parent = pattern.parent;
      }
      if (
        parent.type !== AST_NODE_TYPES.VariableDeclarator &&
        parent.type !== AST_NODE_TYPES.AssignmentExpression
      ) {
        return undefined;
      }
      let result = target(write.writeExpr);
      for (const key of keys) result = member(result, key);
      aliases.set(variable, result);
      return result;
    }

    // An unknown iterable can contain many operations. A conditional is a
    // single-operation workaround only if neither arm can run two operations.
    function maxItems(expression: TSESTree.Node): number {
      const node = unwrap(expression);
      if (node.type === AST_NODE_TYPES.ConditionalExpression) {
        return Math.max(maxItems(node.consequent), maxItems(node.alternate));
      }
      if (node.type === AST_NODE_TYPES.Identifier) {
        const variable = ASTUtils.findVariable(source.getScope(node), node);
        const def = variable?.defs[0];
        // A const array can still grow. Only follow it when it has no other uses.
        if (
          def?.type === "Variable" &&
          def.node.id.type === AST_NODE_TYPES.Identifier &&
          def.node.init &&
          variable?.references.every(
            (ref) =>
              ref.init || ref.identifier === node || !ref.isValueReference,
          )
        ) {
          return maxItems(def.node.init);
        }
      }
      if (node.type !== AST_NODE_TYPES.ArrayExpression) return Infinity;
      let count = 0;
      for (const element of node.elements) {
        if (!element) continue;
        count +=
          element.type === AST_NODE_TYPES.SpreadElement
            ? maxItems(element.argument)
            : 1;
        if (count > 1) break;
      }
      return count;
    }

    return {
      CallExpression(node: TSESTree.CallExpression) {
        const method = target(node.callee);
        if (
          method !== "allSettled" &&
          method !== "call" &&
          method !== "apply" &&
          method !== "bind"
        ) {
          return;
        }
        let input: TSESTree.Node | null =
          node.arguments[method === "allSettled" ? 0 : 1];
        if (!input) return;
        if (method === "apply" || input.type === AST_NODE_TYPES.SpreadElement) {
          const args = unwrap(
            input.type === AST_NODE_TYPES.SpreadElement
              ? input.argument
              : input,
          );
          input =
            args.type === AST_NODE_TYPES.ArrayExpression
              ? args.elements[0]
              : null;
        }
        if (
          input &&
          maxItems(input) === 1 &&
          !consumeLegacy(source.getText(node))
        ) {
          context.report({ node, messageId: "singleOperation" });
        }
      },
    };
  },
});
