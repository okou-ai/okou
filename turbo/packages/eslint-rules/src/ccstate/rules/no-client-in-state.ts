import { ESLintUtils } from "@typescript-eslint/utils";
import { checkClientState, clientStateMessage } from "../client-state.ts";
import { createRule } from "../utils.ts";

export default createRule({
  name: "no-client-in-state",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description:
        "Keep API clients and request callbacks out of ccstate state",
      requiresTypeChecking: true,
    },
    schema: [],
    messages: {
      client: clientStateMessage,
    },
  },
  create(context) {
    const services = ESLintUtils.getParserServices(context);
    return {
      Program(node) {
        checkClientState(
          services.program.getTypeChecker(),
          services.esTreeNodeToTSNodeMap.get(node),
          (position) => {
            context.report({
              loc: context.sourceCode.getLocFromIndex(position),
              messageId: "client",
            });
          },
        );
      },
    };
  },
});
