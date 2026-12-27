import ts from "typescript";

export const clientStateMessage =
  "Read API clients in computed or command instead of storing clients or request functions.";

function variants(type: ts.Type) {
  return type.isUnionOrIntersection() ? type.types : [type];
}

// Request objects and their argument objects can both carry a client. Inspect
// one level of fields, without recursively walking DOM or SDK types in state.
function* members(checker: ts.TypeChecker, type: ts.Type) {
  for (const value of variants(type)) {
    yield value;
    if (
      !(value.flags & ts.TypeFlags.Object) ||
      value.getCallSignatures().length
    ) {
      continue;
    }
    for (const property of value.getProperties()) {
      if (
        property.declarations?.some((d) => !d.getSourceFile().isDeclarationFile)
      ) {
        yield* variants(checker.getTypeOfSymbol(property));
      }
    }
  }
}

function isClient(type: ts.Type): boolean {
  const alias = type.aliasSymbol;
  if (alias?.name === "ApiClientFactory" || alias?.name === "ContractClient") {
    return !!alias.declarations?.some((d) =>
      /[/\\]api-client\.ts$/.test(d.getSourceFile().fileName),
    );
  }
  // A contract alias can hide the mapped type's name, but its declaration
  // still belongs to the API contract package.
  if (
    type
      .getSymbol()
      ?.declarations?.some(
        (d) =>
          ts.isMappedTypeNode(d) &&
          /[/\\]api-contracts[/\\]src[/\\]client[/\\]types\.ts$/.test(
            d.getSourceFile().fileName,
          ) &&
          ts.findAncestor(
            d,
            (ancestor) =>
              ts.isTypeAliasDeclaration(ancestor) &&
              ancestor.name.text === "InitClientReturn",
          ),
      )
  ) {
    return true;
  }
  return type.getCallSignatures().some((signature) => {
    const declaration = signature.declaration;
    return (
      declaration &&
      /[/\\]api-client\.ts$/.test(declaration.getSourceFile().fileName) &&
      ((ts.isArrowFunction(declaration) &&
        declaration.typeParameters?.length === 1 &&
        declaration.typeParameters[0]?.constraint?.getText() ===
          "ClientRouter") ||
        (ts.isFunctionTypeNode(declaration) &&
          ts.isTypeAliasDeclaration(declaration.parent) &&
          declaration.parent.name.text === "ApiClientFactory"))
    );
  });
}

function takesClient(checker: ts.TypeChecker, signature: ts.Signature) {
  for (const parameter of signature.parameters) {
    for (const member of members(checker, checker.getTypeOfSymbol(parameter))) {
      if (isClient(member)) return true;
    }
  }
  return false;
}

function storesClient(checker: ts.TypeChecker, payload: ts.Type) {
  for (const member of members(checker, payload)) {
    if (
      isClient(member) ||
      member.getCallSignatures().some((call) => takesClient(checker, call))
    ) {
      return true;
    }
  }
  return false;
}

export function checkClientState(
  checker: ts.TypeChecker,
  file: ts.SourceFile,
  report: (position: number) => void,
) {
  function visit(node: ts.Node): void {
    // Skip unrelated method calls before asking TypeScript to resolve their
    // signatures. Named imports of state may be locally renamed.
    if (
      ts.isCallExpression(node) &&
      (ts.isIdentifier(node.expression) ||
        (ts.isPropertyAccessExpression(node.expression) &&
          node.expression.name.text === "state") ||
        ts.isElementAccessExpression(node.expression))
    ) {
      const declaration = checker.getResolvedSignature(node)?.declaration;
      if (
        declaration &&
        ts.isFunctionDeclaration(declaration) &&
        declaration.name?.text === "state" &&
        /[/\\]ccstate[/\\](?:(?:core|debug)[/\\])?index\.d\.[cm]?ts$/.test(
          declaration.getSourceFile().fileName,
        )
      ) {
        const init = checker.getTypeAtLocation(node).getProperty("init");
        const payload = init && checker.getTypeOfSymbol(init);
        if (payload && storesClient(checker, payload))
          report(node.getStart(file));
      }
    }
    ts.forEachChild(node, visit);
  }
  visit(file);
}
