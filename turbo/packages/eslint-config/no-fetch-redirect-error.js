function unwrapExpression(node) {
  let current = node;
  while (
    current?.type === "TSAsExpression" ||
    current?.type === "TSNonNullExpression" ||
    current?.type === "TSSatisfiesExpression" ||
    current?.type === "TSTypeAssertion"
  ) {
    current = current.expression;
  }
  return current;
}

function staticStringValue(node) {
  const value = unwrapExpression(node);
  if (!value) {
    return undefined;
  }
  if (value.type === "Literal" && typeof value.value === "string") {
    return value.value;
  }
  if (value.type === "TemplateLiteral" && value.expressions.length === 0) {
    return value.quasis[0]?.value.cooked ?? undefined;
  }
  return undefined;
}

function isRedirectPropertyName(node, computed) {
  if (!computed && node?.type === "Identifier") {
    return node.name === "redirect";
  }
  return staticStringValue(node) === "redirect";
}

export const noFetchRedirectError = {
  meta: {
    type: "problem",
    docs: {
      description:
        'Disallow redirect: "error" in fetch/Request options; omit redirect to use fetch defaults across runtimes.',
    },
    messages: {
      noFetchRedirectError:
        'Do not pass redirect: "error". Cloudflare Workers rejects it before sending the request; omit redirect to use fetch defaults, or use redirect: "manual" only when inspecting an explicit redirect response.',
    },
    schema: [],
  },
  create(context) {
    return {
      "ObjectExpression > Property"(node) {
        if (
          node.kind === "init" &&
          !node.method &&
          isRedirectPropertyName(node.key, node.computed) &&
          staticStringValue(node.value) === "error"
        ) {
          context.report({
            node: node.value,
            messageId: "noFetchRedirectError",
          });
        }
      },
      AssignmentExpression(node) {
        if (
          node.left.type === "MemberExpression" &&
          isRedirectPropertyName(node.left.property, node.left.computed) &&
          staticStringValue(node.right) === "error"
        ) {
          context.report({
            node: node.right,
            messageId: "noFetchRedirectError",
          });
        }
      },
    };
  },
};
