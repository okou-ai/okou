import ts from "typescript";

const ccstateDeclaration =
  /[/\\]node_modules[/\\]ccstate[/\\](?:(?:core|debug)[/\\])?index\.d\.[cm]?ts$/;

function external(declaration: ts.Declaration): boolean {
  return /[/\\]node_modules[/\\]/.test(declaration.getSourceFile().fileName);
}

function isState(type: ts.Type): boolean {
  const symbol = type.getSymbol();
  return (
    symbol?.name === "State" &&
    !!symbol.declarations?.some((declaration) =>
      ccstateDeclaration.test(declaration.getSourceFile().fileName),
    )
  );
}

type Edge = readonly [string, ts.Type];

function objectFlag(type: ts.Type, flag: ts.ObjectFlags): boolean {
  return (
    "objectFlags" in type &&
    typeof type.objectFlags === "number" &&
    !!(type.objectFlags & flag)
  );
}

function reference(type: ts.Type): type is ts.TypeReference {
  return objectFlag(type, ts.ObjectFlags.Reference);
}

function* outputs(checker: ts.TypeChecker, type: ts.Type): Generator<Edge> {
  if (type.isUnionOrIntersection()) {
    for (const member of type.types) yield ["", member];
    return;
  }
  if (type.flags & ts.TypeFlags.TypeParameter) {
    const bound = checker.getBaseConstraintOfType(type);
    if (bound) yield ["", bound];
    return;
  }
  if (!(type.flags & ts.TypeFlags.Object)) return;

  if (
    reference(type) &&
    (checker.isArrayType(type) || checker.isTupleType(type))
  ) {
    for (const item of checker.getTypeArguments(type)) yield ["[]", item];
    return;
  }
  const symbol = type.getSymbol();
  const declaration = symbol?.declarations?.[0];
  // Native and SDK prototypes can have unbounded generic method chains.
  // Follow their data containers and callable outputs, not their input types.
  // Mapped types such as Record and Readonly still need their actual fields.
  if (
    declaration &&
    external(declaration) &&
    !objectFlag(type, ts.ObjectFlags.Mapped)
  ) {
    for (const signature of type.getCallSignatures()) {
      yield ["()", signature.getReturnType()];
    }
    if (!reference(type)) return;
    if (
      ccstateDeclaration.test(declaration.getSourceFile().fileName) &&
      (symbol?.name === "Computed" || symbol?.name === "Command")
    ) {
      const result = checker.getTypeArguments(type)[0];
      if (result) yield [".result", result];
      return;
    }
    if (
      symbol &&
      /^(Promise|PromiseLike|Map|ReadonlyMap|WeakMap|Set|ReadonlySet|WeakSet|Iterable|Iterator|Generator|AsyncIterable|AsyncGenerator|AsyncIterator)$/.test(
        symbol.name,
      )
    ) {
      const args = checker.getTypeArguments(type);
      // Iterator's third argument is the input to next().
      const results = /(?:Iterator|Generator)$/.test(symbol.name)
        ? args.slice(0, 2)
        : args;
      for (const item of results) yield ["<" + symbol.name + ">", item];
    }
    return;
  }
  for (const signature of type.getCallSignatures()) {
    yield ["()", signature.getReturnType()];
  }
  for (const info of checker.getIndexInfosOfType(type))
    yield ["[key]", info.type];
  for (const property of type.getProperties()) {
    // Pick/Omit can surface SDK methods as members of a mapped type. Stay
    // on application fields, including synthetic keys with no declaration.
    if (property.declarations?.length && property.declarations.every(external))
      continue;
    yield ["." + property.name, checker.getTypeOfSymbol(property)];
  }
}

// Only cache a negative result after exhausting the entire reachable graph.
// A recursive edge can point back to a type with a later State property.
function stateReturnPath(checker: ts.TypeChecker) {
  const clean = new WeakSet<ts.Type>();
  return (root: ts.Type): string | undefined => {
    const seen = new Set<ts.Type>();
    const queue: Edge[] = [["return", root]];
    for (const [path, type] of queue) {
      if (clean.has(type) || seen.has(type)) continue;
      if (isState(type)) return path;
      seen.add(type);
      for (const [part, child] of outputs(checker, type)) {
        if (!clean.has(child) && !seen.has(child))
          queue.push([path + part, child]);
      }
    }
    for (const type of seen) clean.add(type);
    return undefined;
  };
}

const legacyPrefix =
  "// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at ";

// Bind each marker to one diagnostic on the immediately following line.
// An obsolete marker must be deleted along with the exposed return.
function legacyMarkers(file: ts.SourceFile) {
  const markers = new Map<number, { position: number; text: string }>();
  if (!file.text.includes(legacyPrefix)) return markers;
  const starts = file.getLineStarts();
  for (const [line, start] of starts.entries()) {
    const text = file.text.slice(start, starts[line + 1]).trim();
    if (text.startsWith(legacyPrefix))
      markers.set(line, { position: start, text });
  }
  return markers;
}

// Both the editor rule and the whole-project lint pass use the same visitor.
// The CLI can walk the compiler tree without building a second ESTree graph.
export function createStateReturnCheck(program: ts.Program) {
  const checker = program.getTypeChecker();
  const inspect = stateReturnPath(checker);
  return (
    file: ts.SourceFile,
    report: (position: number, path: string | undefined) => void,
  ) => {
    const markers = legacyMarkers(file);
    function visit(node: ts.Node): void {
      if (
        ts.isFunctionLike(node) &&
        !ts.isConstructorDeclaration(node) &&
        !ts.isConstructorTypeNode(node) &&
        !ts.isSetAccessorDeclaration(node)
      ) {
        const signature = checker.getSignatureFromDeclaration(node);
        if (signature) {
          const path = inspect(signature.getReturnType());
          if (path) {
            const position = node.getStart(file);
            const previous =
              file.getLineAndCharacterOfPosition(position).line - 1;
            if (markers.get(previous)?.text === legacyPrefix + path) {
              markers.delete(previous);
            } else {
              report(position, path);
            }
          }
        }
      }
      ts.forEachChild(node, visit);
    }
    visit(file);
    for (const marker of markers.values()) report(marker.position, undefined);
  };
}
