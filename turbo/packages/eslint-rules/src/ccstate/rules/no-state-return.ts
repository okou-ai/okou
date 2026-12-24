import { ESLintUtils } from "@typescript-eslint/utils";
import { createStateReturnCheck } from "../state-return.ts";
import { createRule } from "../utils.ts";

export default createRule({
  name: "no-state-return",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description: "Disallow writable ccstate State in function results",
      requiresTypeChecking: true,
    },
    schema: [],
    messages: {
      stale: "Remove the obsolete ccstate/no-state-return legacy marker.",
      exposed:
        "Writable ccstate State at {{path}}. Keep it private and expose computed reads and command writes.",
    },
  },
  create(context) {
    const services = ESLintUtils.getParserServices(context);
    const check = createStateReturnCheck(services.program);
    return {
      Program(node) {
        check(services.esTreeNodeToTSNodeMap.get(node), (position, path) => {
          const loc = context.sourceCode.getLocFromIndex(position);
          if (path === undefined) {
            context.report({ loc, messageId: "stale" });
          } else {
            context.report({ loc, messageId: "exposed", data: { path } });
          }
        });
      },
    };
  },
});
