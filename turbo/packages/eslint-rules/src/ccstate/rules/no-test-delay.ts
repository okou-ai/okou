/** Disallow tests that depend on a real delay, fake timer, or elapsed wall time. */

import {
  AST_NODE_TYPES,
  ASTUtils,
  type TSESTree,
} from "@typescript-eslint/utils";
import { createRule } from "../utils.ts";

type DelayKind = "delay" | "fakeTimer" | "elapsedTime";

interface AllowedTestDelay {
  /** Exact path relative to the linted package (no globs). */
  file: string;
  kinds: DelayKind[];
  /** Why this exception is necessary and how it will be removed. */
  reason: string;
}

type Options = [{ allowed?: AllowedTestDelay[] }];
type MessageIds =
  | "noDelayImport"
  | "noSetTimeout"
  | "noSetInterval"
  | "noBusyWait"
  | "noFakeTimer"
  | "noElapsedTime";

const DELAY_MESSAGE =
  "Do not sleep in tests. Control async work with an owned deferred gate or wait for an observable result.";

const FAKE_TIMER_METHODS = new Set([
  "useFakeTimers",
  "advanceTimersByTime",
  "advanceTimersByTimeAsync",
  "advanceTimersToNextTimer",
  "advanceTimersToNextTimerAsync",
  "setSystemTime",
  "runAllTimers",
  "runAllTimersAsync",
  "runOnlyPendingTimers",
  "runOnlyPendingTimersAsync",
]);

function memberName(node: TSESTree.MemberExpression): string | undefined {
  if (node.property.type === AST_NODE_TYPES.Identifier && !node.computed) {
    return node.property.name;
  }
  if (
    node.property.type === AST_NODE_TYPES.Literal &&
    typeof node.property.value === "string"
  ) {
    return node.property.value;
  }
  return undefined;
}

function isWallClockNow(node: TSESTree.Expression): boolean {
  return (
    node.type === AST_NODE_TYPES.CallExpression &&
    node.callee.type === AST_NODE_TYPES.MemberExpression &&
    node.callee.object.type === AST_NODE_TYPES.Identifier &&
    (node.callee.object.name === "Date" ||
      node.callee.object.name === "performance") &&
    memberName(node.callee) === "now"
  );
}

function isWallClockDelta(node: TSESTree.Expression): boolean {
  return (
    node.type === AST_NODE_TYPES.BinaryExpression &&
    node.operator === "-" &&
    (isWallClockNow(node.left) || isWallClockNow(node.right))
  );
}

function isLoopClock(node: TSESTree.CallExpression): boolean {
  const { callee } = node;
  if (callee.type === AST_NODE_TYPES.Identifier) {
    return callee.name === "monotonicNow";
  }
  if (isWallClockNow(node)) {
    return true;
  }
  if (
    callee.type !== AST_NODE_TYPES.MemberExpression ||
    callee.object.type !== AST_NODE_TYPES.MemberExpression ||
    !ASTUtils.isIdentifier(callee.object.object)
  ) {
    return false;
  }
  const clock = memberName(callee.object);
  return (
    ["globalThis", "window"].includes(callee.object.object.name) &&
    (clock === "Date" || clock === "performance") &&
    memberName(callee) === "now"
  );
}

export default createRule<Options, MessageIds>({
  name: "no-test-delay",
  defaultOptions: [{}],
  meta: {
    type: "problem",
    docs: {
      description:
        "Disallow real delays, fake timers, and wall-clock assertions in tests",
    },
    schema: [
      {
        type: "object",
        additionalProperties: false,
        properties: {
          allowed: {
            type: "array",
            items: {
              type: "object",
              additionalProperties: false,
              required: ["file", "kinds", "reason"],
              properties: {
                file: { type: "string", minLength: 1 },
                kinds: {
                  type: "array",
                  minItems: 1,
                  uniqueItems: true,
                  items: {
                    type: "string",
                    enum: ["delay", "fakeTimer", "elapsedTime"],
                  },
                },
                reason: { type: "string", minLength: 1 },
              },
            },
          },
        },
      },
    ],
    messages: {
      noDelayImport: DELAY_MESSAGE,
      noSetTimeout: DELAY_MESSAGE,
      noSetInterval: DELAY_MESSAGE,
      noBusyWait:
        "Do not spin on a clock in tests. Advance a controlled clock or wait for an observable result.",
      noFakeTimer:
        "Do not use fake timers in tests. Use the scoped application clock or synchronize on observable behavior.",
      noElapsedTime:
        "Do not assert elapsed wall-clock time. Assert the observable outcome or use the scoped application clock.",
    },
  },
  create(context, [options]) {
    const file = context.filename.replaceAll("\\", "/");
    const allowedKinds = new Set<DelayKind>();
    for (const entry of options.allowed ?? []) {
      if (file.endsWith(`/${entry.file}`)) {
        for (const kind of entry.kinds) {
          allowedKinds.add(kind);
        }
      }
    }

    function isElapsedAssertion(
      argument: TSESTree.CallExpressionArgument,
    ): boolean {
      if (argument.type === AST_NODE_TYPES.SpreadElement) {
        return false;
      }
      if (isWallClockDelta(argument)) {
        return true;
      }
      if (argument.type !== AST_NODE_TYPES.Identifier) {
        return false;
      }
      let scope: ReturnType<typeof context.sourceCode.getScope> | null =
        context.sourceCode.getScope(argument);
      while (scope) {
        const variable = scope.set.get(argument.name);
        if (variable) {
          return variable.defs.some((definition) => {
            return (
              definition.node.type === AST_NODE_TYPES.VariableDeclarator &&
              definition.node.parent.kind === "const" &&
              definition.node.init !== null &&
              isWallClockDelta(definition.node.init)
            );
          });
        }
        scope = scope.upper;
      }
      return false;
    }

    function checkLoop(
      loop:
        | TSESTree.WhileStatement
        | TSESTree.DoWhileStatement
        | TSESTree.ForStatement,
    ) {
      const { test, body } = loop;
      const update =
        loop.type === AST_NODE_TYPES.ForStatement ? loop.update : null;
      const unbounded =
        !test || (test.type === AST_NODE_TYPES.Literal && Boolean(test.value));

      function readsClock(node: TSESTree.Node, followWrites = true): boolean {
        switch (node.type) {
          case AST_NODE_TYPES.CallExpression:
            if (
              node.callee.type === AST_NODE_TYPES.MemberExpression &&
              ASTUtils.isIdentifier(node.callee.object) &&
              node.callee.object.name === "Math"
            ) {
              return node.arguments.some((arg) =>
                readsClock(arg, followWrites),
              );
            }
            return isLoopClock(node);
          case AST_NODE_TYPES.BinaryExpression:
          case AST_NODE_TYPES.LogicalExpression:
            return (
              readsClock(node.left, followWrites) ||
              readsClock(node.right, followWrites)
            );
          case AST_NODE_TYPES.UnaryExpression:
            return readsClock(node.argument, followWrites);
          case AST_NODE_TYPES.ChainExpression:
          case AST_NODE_TYPES.TSAsExpression:
          case AST_NODE_TYPES.TSNonNullExpression:
            return readsClock(node.expression, followWrites);
          case AST_NODE_TYPES.AssignmentExpression:
            return readsClock(node.right, followWrites);
          case AST_NODE_TYPES.Identifier: {
            if (!followWrites) {
              return false;
            }
            // Follow one local sample per iteration, never a fixed start time
            // from before the loop, a for initializer, or a nested callback.
            const scope = context.sourceCode.getScope(node);
            const variable = ASTUtils.findVariable(scope, node.name);
            return (
              variable?.references.some(
                ({ from, writeExpr }) =>
                  writeExpr != null &&
                  from.variableScope === scope.variableScope &&
                  writeExpr.range[0] >= (update ?? body).range[0] &&
                  writeExpr.range[1] <= body.range[1] &&
                  readsClock(writeExpr, false),
              ) ?? false
            );
          }
          default:
            return false;
        }
      }

      // Only a clock guard that controls iteration matters. Stop at nested
      // functions and loops, which have their own control flow.
      function hasTimedJump(
        statement: TSESTree.Statement,
        timed = false,
      ): boolean {
        switch (statement.type) {
          case AST_NODE_TYPES.BlockStatement:
            return statement.body.some((child) => hasTimedJump(child, timed));
          case AST_NODE_TYPES.IfStatement: {
            const guarded = timed || readsClock(statement.test);
            return (
              hasTimedJump(statement.consequent, guarded) ||
              (statement.alternate !== null &&
                hasTimedJump(statement.alternate, guarded))
            );
          }
          case AST_NODE_TYPES.ContinueStatement:
            // A counted for-loop still advances when filtering items by time.
            return timed && (unbounded || !update);
          case AST_NODE_TYPES.BreakStatement:
          case AST_NODE_TYPES.ReturnStatement:
          case AST_NODE_TYPES.ThrowStatement:
            return timed;
          default:
            return false;
        }
      }

      const only =
        body.type === AST_NODE_TYPES.BlockStatement && body.body.length === 1
          ? body.body[0]
          : body;
      const spins =
        unbounded &&
        only.type === AST_NODE_TYPES.ExpressionStatement &&
        readsClock(only.expression);
      if ((test && readsClock(test)) || hasTimedJump(body) || spins) {
        context.report({ node: loop, messageId: "noBusyWait" });
      }
    }

    return {
      WhileStatement: checkLoop,
      DoWhileStatement: checkLoop,
      ForStatement: checkLoop,
      ImportDeclaration(node) {
        if (allowedKinds.has("delay")) {
          return;
        }
        const source = node.source.value;
        const delayImports = source === "signal-timers" || source === "msw";
        const timerImports =
          source === "node:timers/promises" ||
          source === "node:timers" ||
          source === "timers/promises" ||
          source === "timers";
        if (!delayImports && !timerImports) {
          return;
        }
        for (const specifier of node.specifiers) {
          if (specifier.type !== AST_NODE_TYPES.ImportSpecifier) {
            continue;
          }
          const imported =
            specifier.imported.type === AST_NODE_TYPES.Identifier
              ? specifier.imported.name
              : specifier.imported.value;
          if (
            (delayImports && imported === "delay") ||
            (timerImports &&
              (imported === "setTimeout" || imported === "setInterval"))
          ) {
            context.report({ node: specifier, messageId: "noDelayImport" });
          }
        }
      },
      CallExpression(node) {
        if (node.callee.type === AST_NODE_TYPES.Identifier) {
          if (!allowedKinds.has("delay") && node.callee.name === "setTimeout") {
            context.report({ node, messageId: "noSetTimeout" });
          }
          if (
            !allowedKinds.has("delay") &&
            node.callee.name === "setInterval"
          ) {
            context.report({ node, messageId: "noSetInterval" });
          }
          if (
            !allowedKinds.has("elapsedTime") &&
            node.callee.name === "expect" &&
            node.arguments[0] &&
            isElapsedAssertion(node.arguments[0])
          ) {
            context.report({ node, messageId: "noElapsedTime" });
          }
          return;
        }
        if (
          !allowedKinds.has("fakeTimer") &&
          node.callee.type === AST_NODE_TYPES.MemberExpression &&
          node.callee.object.type === AST_NODE_TYPES.Identifier &&
          node.callee.object.name === "vi" &&
          FAKE_TIMER_METHODS.has(memberName(node.callee) ?? "")
        ) {
          context.report({ node, messageId: "noFakeTimer" });
        }
        if (
          !allowedKinds.has("delay") &&
          node.callee.type === AST_NODE_TYPES.MemberExpression &&
          node.callee.object.type === AST_NODE_TYPES.Identifier &&
          (node.callee.object.name === "window" ||
            node.callee.object.name === "globalThis")
        ) {
          const method = memberName(node.callee);
          if (method === "setTimeout" || method === "setInterval") {
            context.report({
              node,
              messageId:
                method === "setTimeout" ? "noSetTimeout" : "noSetInterval",
            });
          }
        }
      },
    };
  },
});
