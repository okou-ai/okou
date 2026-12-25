/** Disallow delays, fake timers, and real-time dependencies in tests. */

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
  | "noElapsedTime"
  | "noRealClockMock";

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

export default createRule<Options, MessageIds>({
  name: "no-test-delay",
  defaultOptions: [{}],
  meta: {
    type: "problem",
    docs: {
      description:
        "Disallow sleeps, busy waits, fake timers, and real-time assertions or clock mocks in tests",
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
      noRealClockMock:
        "Do not read the real clock in a clock mock. Return a test-controlled value and advance it explicitly.",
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

    function isClockBinding(id: TSESTree.Identifier): boolean {
      // A local test double can shadow a global or an imported clock.
      const definition = ASTUtils.findVariable(
        context.sourceCode.getScope(id),
        id,
      )?.defs[0];
      return !definition || definition.type === "ImportBinding";
    }

    function isWallClockMethod(node: TSESTree.Node): boolean {
      if (
        node.type !== AST_NODE_TYPES.MemberExpression ||
        memberName(node) !== "now"
      ) {
        return false;
      }
      const { object } = node;
      if (ASTUtils.isIdentifier(object)) {
        return (
          (object.name === "Date" || object.name === "performance") &&
          isClockBinding(object)
        );
      }
      if (
        object.type !== AST_NODE_TYPES.MemberExpression ||
        !ASTUtils.isIdentifier(object.object)
      ) {
        return false;
      }
      const clock = memberName(object);
      return (
        (clock === "Date" || clock === "performance") &&
        (object.object.name === "globalThis" ||
          object.object.name === "window") &&
        isClockBinding(object.object)
      );
    }

    function isWallClockNow(node: TSESTree.Node | undefined): boolean {
      return (
        node?.type === AST_NODE_TYPES.CallExpression &&
        isWallClockMethod(node.callee)
      );
    }

    function isWallClockDelta(node: TSESTree.Expression): boolean {
      return (
        node.type === AST_NODE_TYPES.BinaryExpression &&
        node.operator === "-" &&
        (isWallClockNow(node.left) || isWallClockNow(node.right))
      );
    }

    function clockCallName({
      callee,
    }: TSESTree.CallExpression): string | undefined {
      if (callee.type === AST_NODE_TYPES.MemberExpression) {
        return memberName(callee);
      }
      if (!ASTUtils.isIdentifier(callee)) {
        return undefined;
      }
      const definition = ASTUtils.findVariable(
        context.sourceCode.getScope(callee),
        callee,
      )?.defs[0];
      if (definition?.node.type === AST_NODE_TYPES.ImportSpecifier) {
        const { imported } = definition.node;
        return ASTUtils.isIdentifier(imported) ? imported.name : imported.value;
      }
      return definition ? undefined : callee.name;
    }

    function isRealClockMock(node: TSESTree.CallExpression): boolean {
      let reader: TSESTree.Node | null = node.arguments[0];
      if (
        !reader ||
        (!ASTUtils.isFunction(reader) &&
          !ASTUtils.isIdentifier(reader) &&
          reader.type !== AST_NODE_TYPES.MemberExpression)
      ) {
        return false;
      }
      const name = clockCallName(node);
      if (name !== "mockNow" && name !== "mockMonotonicNow") {
        return false;
      }
      if (reader.type === AST_NODE_TYPES.Identifier) {
        const definition = ASTUtils.findVariable(
          context.sourceCode.getScope(reader),
          reader.name,
        )?.defs[0];
        if (definition?.type === "FunctionName") {
          reader = definition.node;
        } else if (
          definition?.type === "Variable" &&
          definition.parent.kind === "const"
        ) {
          reader = definition.node.init;
        }
      }
      if (!ASTUtils.isFunction(reader)) {
        return reader !== null && isWallClockMethod(reader);
      }

      // Reuse the callback's external references, excluding nested functions.
      const scope = context.sourceCode.getScope(reader);
      return scope.through.some(({ from, identifier }) => {
        if (
          from.variableScope !== scope ||
          identifier.parent.type !== AST_NODE_TYPES.MemberExpression
        ) {
          return false;
        }
        const clock =
          identifier.name === "globalThis" || identifier.name === "window"
            ? identifier.parent
            : identifier;
        return isWallClockNow(clock.parent.parent);
      });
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
      const variable = ASTUtils.findVariable(
        context.sourceCode.getScope(argument),
        argument,
      );
      return (
        variable?.defs.some(
          ({ node }) =>
            node.type === AST_NODE_TYPES.VariableDeclarator &&
            node.parent.kind === "const" &&
            node.init !== null &&
            isWallClockDelta(node.init),
        ) ?? false
      );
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

      function readsClock(
        node: TSESTree.Node,
        seen = new Set<TSESTree.Node>(),
      ): boolean {
        switch (node.type) {
          case AST_NODE_TYPES.CallExpression:
            if (
              node.callee.type === AST_NODE_TYPES.MemberExpression &&
              ASTUtils.isIdentifier(node.callee.object) &&
              node.callee.object.name === "Math"
            ) {
              return node.arguments.some((arg) => readsClock(arg, seen));
            }
            return (
              isWallClockNow(node) || clockCallName(node) === "monotonicNow"
            );
          case AST_NODE_TYPES.BinaryExpression:
          case AST_NODE_TYPES.LogicalExpression:
            return readsClock(node.left, seen) || readsClock(node.right, seen);
          case AST_NODE_TYPES.UnaryExpression:
            return readsClock(node.argument, seen);
          case AST_NODE_TYPES.ChainExpression:
          case AST_NODE_TYPES.TSAsExpression:
          case AST_NODE_TYPES.TSNonNullExpression:
            return readsClock(node.expression, seen);
          case AST_NODE_TYPES.AssignmentExpression:
            return readsClock(node.right, seen);
          case AST_NODE_TYPES.Identifier: {
            // Follow only writes made during this loop, including intermediate
            // calculations. Stop on cycles such as n = n + 1.
            if (seen.has(node)) {
              return false;
            }
            seen.add(node);
            const scope = context.sourceCode.getScope(node);
            const variable = ASTUtils.findVariable(scope, node.name);
            return (
              variable?.references.some(
                ({ from, writeExpr }) =>
                  writeExpr != null &&
                  from.variableScope === scope.variableScope &&
                  writeExpr.range[0] >= (update ?? body).range[0] &&
                  writeExpr.range[1] <= body.range[1] &&
                  readsClock(writeExpr, seen),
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
          case AST_NODE_TYPES.BreakStatement:
          case AST_NODE_TYPES.ReturnStatement:
          case AST_NODE_TYPES.ThrowStatement:
            return timed;
          default:
            return false;
        }
      }

      function isClockSample(statement: TSESTree.Statement): boolean {
        if (statement.type === AST_NODE_TYPES.ExpressionStatement) {
          return readsClock(statement.expression);
        }
        return (
          statement.type === AST_NODE_TYPES.VariableDeclaration &&
          statement.declarations.every(({ init }) => init && readsClock(init))
        );
      }

      // Counting spins is still a wait. Counted for-loops and queue
      // consumers can instead use time to filter the current item.
      const statements =
        body.type === AST_NODE_TYPES.BlockStatement ? body.body : [body];
      const guardsOnly =
        !update &&
        statements.every(
          (statement) =>
            statement.type === AST_NODE_TYPES.IfStatement ||
            (statement.type === AST_NODE_TYPES.ExpressionStatement &&
              statement.expression.type === AST_NODE_TYPES.UpdateExpression) ||
            isClockSample(statement),
        );
      const filtersItems =
        !guardsOnly &&
        test?.type === AST_NODE_TYPES.LogicalExpression &&
        test.operator === "&&" &&
        [test.left, test.right].some(
          (part) =>
            part.type === AST_NODE_TYPES.MemberExpression &&
            (memberName(part) === "length" || memberName(part) === "size"),
        );
      const spins =
        unbounded && statements.length > 0 && statements.every(isClockSample);
      if (
        (test && !filtersItems && readsClock(test)) ||
        ((unbounded || guardsOnly) && hasTimedJump(body)) ||
        spins
      ) {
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
        if (isRealClockMock(node)) {
          context.report({ node, messageId: "noRealClockMock" });
        }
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
