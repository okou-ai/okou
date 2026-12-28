import { ccstatePrimitive, createRule, isComputedCallback } from "../utils.ts";

export default createRule({
  name: "no-state-in-computed",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description: "Keep writable state outside computed reads",
    },
    schema: [],
    messages: {
      nestedState:
        "A recomputation would replace this state. Create it in the owning module or setup and read it with get().",
    },
  },
  create({ sourceCode, report }) {
    return {
      CallExpression(node) {
        const owner = sourceCode.getScope(node).variableScope.block;
        if (
          isComputedCallback(sourceCode, owner) &&
          ccstatePrimitive(sourceCode, node) === "state"
        ) {
          report({ node, messageId: "nestedState" });
        }
      },
    };
  },
});
