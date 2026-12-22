import {
  AST_NODE_TYPES,
  ASTUtils,
  type TSESTree,
  type TSESLint,
} from "@typescript-eslint/utils";

export function methodName(
  node: TSESTree.MemberExpression,
  source: TSESLint.SourceCode,
): string | undefined {
  if (!node.computed && node.property.type === AST_NODE_TYPES.Identifier)
    return node.property.name;
  const value = ASTUtils.getStaticValue(
    node.property,
    source.getScope(node.property),
  )?.value;
  return typeof value === "string" ? value : undefined;
}

export function calledReference(
  node: TSESTree.Identifier,
  source: TSESLint.SourceCode,
  visited = new Set<string>(),
): boolean {
  if (visited.has(node.name)) return false;
  visited.add(node.name);
  const variable = ASTUtils.findVariable(source.getScope(node), node.name);
  return (
    variable?.references.some(({ identifier }) => {
      const parent = identifier.parent;
      if (
        parent?.type === AST_NODE_TYPES.CallExpression &&
        parent.callee === identifier
      )
        return true;
      if (
        parent?.type === AST_NODE_TYPES.MemberExpression &&
        parent.object === identifier &&
        ["bind", "call", "apply"].includes(methodName(parent, source) ?? "")
      )
        return true;
      return (
        parent?.type === AST_NODE_TYPES.VariableDeclarator &&
        parent.init === identifier &&
        parent.id.type === AST_NODE_TYPES.Identifier &&
        calledReference(parent.id, source, visited)
      );
    }) ?? false
  );
}

/** Name callback owners without binding a legacy site to a line number. */
export function callOwner(node: TSESTree.Node): string {
  const owners: string[] = [];
  for (let ancestor = node.parent; ancestor; ancestor = ancestor.parent) {
    if (ancestor.type === AST_NODE_TYPES.FunctionDeclaration && ancestor.id)
      owners.unshift(ancestor.id.name);
    else if (
      ancestor.type === AST_NODE_TYPES.ArrowFunctionExpression ||
      ancestor.type === AST_NODE_TYPES.FunctionExpression
    ) {
      if (ancestor.type === AST_NODE_TYPES.FunctionExpression && ancestor.id)
        owners.unshift(ancestor.id.name);
      else {
        let binding: TSESTree.Node | undefined = ancestor.parent;
        while (
          binding &&
          ![
            AST_NODE_TYPES.VariableDeclarator,
            AST_NODE_TYPES.FunctionDeclaration,
            AST_NODE_TYPES.ArrowFunctionExpression,
            AST_NODE_TYPES.FunctionExpression,
            AST_NODE_TYPES.Program,
          ].includes(binding.type)
        )
          binding = binding.parent;
        if (
          binding?.type === AST_NODE_TYPES.VariableDeclarator &&
          binding.id.type === AST_NODE_TYPES.Identifier
        )
          owners.unshift(binding.id.name);
      }
    }
  }
  return owners.join("/") || "<module>";
}
