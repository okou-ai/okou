import {
  AST_NODE_TYPES,
  ASTUtils,
  type TSESLint,
  type TSESTree,
} from "@typescript-eslint/utils";
import { createRule, isComputedCallback } from "../utils.ts";

// Follow property reads and immutable aliases. A spread or a call that builds
// a new object breaks the chain.
function readsInput(source: TSESLint.SourceCode, node: TSESTree.Node): boolean {
  switch (node.type) {
    case AST_NODE_TYPES.MemberExpression:
      return readsInput(source, node.object);
    case AST_NODE_TYPES.AwaitExpression:
      return readsInput(source, node.argument);
    case AST_NODE_TYPES.TSNonNullExpression:
    case AST_NODE_TYPES.TSAsExpression:
    case AST_NODE_TYPES.TSSatisfiesExpression:
    case AST_NODE_TYPES.ChainExpression:
      return readsInput(source, node.expression);
    case AST_NODE_TYPES.Identifier: {
      const decl = ASTUtils.findVariable(source.getScope(node), node)?.defs[0]
        ?.node;
      return (
        decl?.type === AST_NODE_TYPES.VariableDeclarator &&
        decl.parent.kind === "const" &&
        decl.id.type === AST_NODE_TYPES.Identifier &&
        !!decl.init &&
        decl.init.range[1] <= node.range[0] &&
        readsInput(source, decl.init)
      );
    }
    case AST_NODE_TYPES.CallExpression: {
      const { callee } = node;
      if (callee.type !== AST_NODE_TYPES.Identifier) {
        return false;
      }
      const def = ASTUtils.findVariable(source.getScope(callee), callee)
        ?.defs[0];
      return (
        def?.type === "Parameter" &&
        def.node.params[0] === def.name &&
        isComputedCallback(source, def.node)
      );
    }
    default:
      return false;
  }
}

export default createRule({
  name: "no-mutate-computed-input",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description: "Prevent property writes to values read by computed()",
    },
    schema: [],
    messages: {
      mutateInput:
        "Mutating a computed input bypasses invalidation. Derive a new value or update the owning state in a command.",
    },
  },
  create(context) {
    function check(target: TSESTree.Node) {
      if (
        target.type === AST_NODE_TYPES.MemberExpression &&
        readsInput(context.sourceCode, target.object)
      ) {
        context.report({ node: target, messageId: "mutateInput" });
      }
    }
    return {
      AssignmentExpression(node) {
        check(node.left);
      },
      UpdateExpression(node) {
        check(node.argument);
      },
      UnaryExpression(node) {
        if (node.operator === "delete") {
          const { argument } = node;
          check(
            argument.type === AST_NODE_TYPES.ChainExpression
              ? argument.expression
              : argument,
          );
        }
      },
    };
  },
});
