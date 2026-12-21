import { readFile } from "node:fs/promises";
import { basename } from "node:path";
import MagicString from "magic-string";
import ts from "typescript";

// Closed grammar for the pinned Zod version. In particular, no callbacks,
// user functions, property reads, spreads, metadata or registry mutations.
const constructors = new Set(
  (
    "array boolean discriminatedUnion email enum literal never null number object " +
    "record strictObject string tuple union unknown url uuid coerce.number " +
    "coerce.boolean iso.datetime iso.date"
  ).split(" "),
);
const methods = new Set(
  (
    "array catchall default extend finite int length max min nonempty nonnegative " +
    "nullable nullish optional or passthrough positive readonly regex safe strict " +
    "toLowerCase trim"
  ).split(" "),
);
const shapeMethods = new Set([...methods, "refine", "superRefine"]);
const wrappers = new Set(["array", "optional", "nullable", "nullish"]);
const fields = new Set(["headers", "pathParams", "query", "body"]);

function unwrap(node) {
  while (
    ts.isAsExpression(node) ||
    ts.isSatisfiesExpression(node) ||
    ts.isParenthesizedExpression(node)
  ) {
    node = node.expression;
  }
  return node;
}

function imports(file, bindingId) {
  const zod = new Map();
  const factories = new Set();
  for (const stmt of file.statements) {
    if (!ts.isImportDeclaration(stmt) || stmt.importClause?.isTypeOnly) {
      continue;
    }
    const bindings = stmt.importClause?.namedBindings;
    if (!bindings || !ts.isNamedImports(bindings)) {
      continue;
    }
    const from = stmt.moduleSpecifier.text;
    for (const binding of bindings.elements) {
      if (binding.isTypeOnly) {
        continue;
      }
      const name = (binding.propertyName ?? binding.name).text;
      if (from === "zod") {
        zod.set(bindingId(binding.name), name);
      }
      if (
        file.fileName.includes("/api-contracts/src/contracts/") &&
        (from === "./base" || from === "./trpc-contract") &&
        name === "initContract"
      ) {
        factories.add(bindingId(binding.name));
      }
    }
  }

  return { zod, factories };
}

function schemaPredicate(symbol, zod, lazy, eager) {
  function pureValue(node) {
    const n = unwrap(node);
    if (
      ts.isLiteralExpression(n) ||
      [
        ts.SyntaxKind.TrueKeyword,
        ts.SyntaxKind.FalseKeyword,
        ts.SyntaxKind.NullKeyword,
      ].includes(n.kind)
    ) {
      return true;
    }
    if (ts.isArrayLiteralExpression(n)) {
      return n.elements.every(pureValue);
    }
    if (ts.isObjectLiteralExpression(n)) {
      return n.properties.every((p) => {
        return (
          ts.isPropertyAssignment(p) &&
          !ts.isComputedPropertyName(p.name) &&
          p.name.text !== "__proto__" &&
          pureValue(p.initializer)
        );
      });
    }
    // A prior const from a known builder can be read even if its
    // arguments had effects. Its initializer remains in its original place.
    return (ts.isIdentifier(n) && eager.has(symbol(n))) || schema(n);
  }

  function schema(n) {
    if (ts.isIdentifier(n)) {
      return lazy.has(symbol(n));
    }
    if (
      !ts.isCallExpression(n) ||
      n.questionDotToken ||
      !n.arguments.every(pureValue)
    ) {
      return false;
    }
    const fn = n.expression;
    if (ts.isIdentifier(fn)) {
      return constructors.has(zod.get(symbol(fn)));
    }
    if (!ts.isPropertyAccessExpression(fn) || fn.questionDotToken) {
      return false;
    }
    const base = fn.expression;
    if (
      ts.isIdentifier(base) &&
      constructors.has(zod.get(symbol(base)) + "." + fn.name.text)
    ) {
      return true;
    }
    // An eager schema may carry refinements. Only wrap it, never defer
    // an operation like extend that could reject its shape at startup.
    if (ts.isIdentifier(base) && eager.has(symbol(base))) {
      return wrappers.has(fn.name.text) && !n.arguments.length;
    }
    // extend can throw on refined objects or non-plain shapes. Neither
    // the receiver grammar nor the shape may include such operations.
    if (
      fn.name.text === "extend" &&
      (n.arguments.length !== 1 ||
        !ts.isObjectLiteralExpression(n.arguments[0]))
    ) {
      return false;
    }
    return methods.has(fn.name.text) && schema(base);
  }

  return schema;
}

// Peel only known builders. Never move a refinement or an effectful
// argument, even if the fields of the underlying shape can wait.
function rootCall(call) {
  while (
    ts.isCallExpression(call) &&
    ts.isPropertyAccessExpression(call.expression) &&
    !call.questionDotToken &&
    !call.expression.questionDotToken &&
    shapeMethods.has(call.expression.name.text)
  ) {
    call = unwrap(call.expression.expression);
  }
  if (
    ts.isCallExpression(call) &&
    !call.questionDotToken &&
    ts.isIdentifier(call.expression)
  ) {
    return call;
  }
}

// Zod 4 copies a shape on first read. Even when the object itself has
// eager consumers, its pure fields can wait. A clone may read the same
// shape independently, so share the memoized values across reads.
function deferShape(value, zodName, deferField) {
  const call = rootCall(value);
  if (!call) {
    return;
  }
  const name = zodName(call.expression);
  if (name === "array" && call.arguments.length) {
    deferShape(unwrap(call.arguments[0]), zodName, deferField);
    return;
  }
  if (name === "union" || name === "discriminatedUnion" || name === "tuple") {
    const items = call.arguments[name === "discriminatedUnion" ? 1 : 0];
    if (items && ts.isArrayLiteralExpression(items)) {
      for (const item of items.elements) {
        deferShape(unwrap(item), zodName, deferField);
      }
    }
    return;
  }
  if (name !== "object" && name !== "strictObject") {
    return;
  }
  // Mixing spread data properties with generated getters can change
  // enumeration order in workerd, including the first validation issue.
  const shape = call.arguments[0];
  if (
    !shape ||
    !ts.isObjectLiteralExpression(shape) ||
    shape.properties.some((p) => {
      return ts.isSpreadAssignment(p) || ts.isComputedPropertyName(p.name);
    })
  ) {
    return;
  }
  for (const field of properties(shape)) {
    if (ts.isIdentifier(field.name) && field.name.text !== "__proto__") {
      deferField(field);
    }
  }
}

function properties(value) {
  return value && ts.isObjectLiteralExpression(value)
    ? value.properties.filter(ts.isPropertyAssignment)
    : [];
}

function router(spec, deferField) {
  for (const entry of properties(spec)) {
    const props = properties(entry.initializer);
    const path = props.find((p) => {
      return p.name.text === "path";
    })?.initializer;
    if (!path || !ts.isStringLiteral(path)) {
      continue;
    }
    for (const p of props) {
      const key = p.name.text;
      if (fields.has(key)) {
        deferField(p);
      }
      if (key === "responses") {
        for (const status of properties(p.initializer).filter(isStatus)) {
          deferField(status);
        }
      }
    }
  }
}

function isStatus(p) {
  return /^\d{3}$/.test(p.name.text);
}

function rewriteReferences(file, output, checker, lazy) {
  function rewrite(node) {
    if (
      ts.isTypeNode(node) ||
      ts.isImportDeclaration(node) ||
      ts.isExportDeclaration(node)
    ) {
      return;
    }
    if (ts.isIdentifier(node)) {
      const parent = node.parent;
      const shorthand = ts.isShorthandPropertyAssignment(parent);
      if (!shorthand && parent.name === node) {
        return;
      }
      const binding = shorthand
        ? checker.getShorthandAssignmentValueSymbol(parent)
        : checker.getSymbolAtLocation(node);
      if (lazy.has(binding)) {
        output.overwrite(
          node.getStart(file),
          node.end,
          (shorthand ? node.text + ":" : "") + lazy.get(binding) + "()",
          { contentOnly: true },
        );
      }
    }
    ts.forEachChild(node, rewrite);
  }
  rewrite(file);
}

// Analyze one module at a time. Bind by declaration identity so an alias
// works and shadowing cannot turn a parameter into a schema factory.
export function lowerSchemas(path, text) {
  const file = ts.createSourceFile(path, text, ts.ScriptTarget.Latest, true);
  const options = { noLib: true, noResolve: true, types: [] };
  const program = ts.createProgram([path], options, {
    ...ts.createCompilerHost(options),
    getSourceFile: () => {
      return file;
    },
  });
  const checker = program.getTypeChecker();
  const symbol = (id) => {
    return checker.getSymbolAtLocation(id);
  };
  function bindingId(id) {
    const value = symbol(id);
    if (!value) {
      throw new Error(`Unbound declaration ${id.text} in ${path}`);
    }
    return value;
  }
  const { zod, factories } = imports(file, bindingId);
  const contracts = new Set();
  const lazy = new Map();
  const eager = new Set();
  const schema = schemaPredicate(symbol, zod, lazy, eager);
  const output = new MagicString(text);
  const cache = [];

  function slot() {
    const name = "__workerZod" + cache.length;
    cache.push(name);
    return name;
  }

  // External consumers still see a concrete, eager schema. esbuild may drop
  // the pure binding if only the local getter is used. Both share one cache.
  function deferBinding(stmt, decl, id) {
    const name = slot();
    const getter = name + "Get";
    lazy.set(id, getter);
    const value = decl.initializer;
    const prefix = text.slice(stmt.getStart(file), value.getStart(file));
    output.overwrite(
      stmt.getStart(file),
      value.getStart(file),
      `const ${getter}=()=>${name}??=(`,
    );
    output.appendLeft(value.end, `); ${prefix}/* @__PURE__ */ ${getter}()`);
  }

  function zodName(id) {
    return zod.get(symbol(id));
  }

  function deferField(prop) {
    const value = unwrap(prop.initializer);
    if (!schema(value)) {
      deferShape(value, zodName, deferField);
      return;
    }
    const memo = ts.isIdentifier(value) ? "" : slot() + "??=";
    output.overwrite(
      prop.getStart(file),
      prop.initializer.getStart(file),
      `get ${prop.name.getText(file)}(){return ${memo}(`,
    );
    output.appendLeft(prop.initializer.end, ")}");
  }

  for (const stmt of file.statements) {
    if (
      !ts.isVariableStatement(stmt) ||
      !(stmt.declarationList.flags & ts.NodeFlags.Const) ||
      stmt.declarationList.declarations.length !== 1
    ) {
      continue;
    }
    const [decl] = stmt.declarationList.declarations;
    if (!ts.isIdentifier(decl.name) || !decl.initializer) {
      continue;
    }
    const n = unwrap(decl.initializer);
    if (!ts.isCallExpression(n)) {
      continue;
    }
    deferShape(n, zodName, deferField);
    const fn = n.expression;
    const id = bindingId(decl.name);
    if (ts.isIdentifier(fn) && factories.has(symbol(fn))) {
      contracts.add(id);
    } else if (
      ts.isPropertyAccessExpression(fn) &&
      fn.name.text === "router" &&
      ts.isIdentifier(fn.expression) &&
      contracts.has(symbol(fn.expression))
    ) {
      router(n.arguments[0], deferField);
    } else if (schema(n)) {
      deferBinding(stmt, decl, id);
    } else {
      const root = rootCall(n);
      if (root && constructors.has(zodName(root.expression))) {
        eager.add(id);
      }
    }
  }

  if (!cache.length) {
    return;
  }
  if (text.includes("__workerZod")) {
    throw new Error(`Worker schema binding collision in ${path}`);
  }
  rewriteReferences(file, output, checker, lazy);
  output.prepend("let " + cache.join(",") + ";\n");
  const map = output.generateMap({
    source: basename(path),
    includeContent: true,
    hires: "boundary",
  });
  return output.toString() + "\n//# sourceMappingURL=" + map.toUrl();
}

export const workerSchemas = {
  name: "worker-schemas",
  setup(builder) {
    // Both SDKs already memoize each protocol revision on first validation.
    // Skip only their explicit workerd warm-up. Keep the native validator,
    // CORS behavior, transport stubs and each package's own wire registries.
    builder.onLoad(
      {
        filter:
          /\/@modelcontextprotocol\/(client|server)\/dist\/shimsWorkerd\.mjs$/,
      },
      async ({ path }) => {
        const source = await readFile(path, "utf8");
        const warmup = /^preloadSchemas\(\);$/gm;
        if (source.match(warmup)?.length !== 1) {
          throw new Error(`Review MCP schema warm-up in ${path}`);
        }
        return { contents: source.replace(warmup, ""), loader: "js" };
      },
    );
    builder.onLoad(
      {
        filter:
          /\/(packages\/api-contracts\/src\/(contracts|validators)\/.*|packages\/connectors\/src\/.*|packages\/core\/src\/wechat-client|apps\/api\/src\/(signals|lib)\/.*)\.ts$/,
      },
      async ({ path }) => {
        if (
          path.includes("/node_modules/") ||
          /\/(?:api-contracts|api|connectors)\/src\/.*mcp/.test(path)
        ) {
          return;
        }
        const text = await readFile(path, "utf8");
        if (!/["']zod["']/.test(text)) {
          return;
        }
        const contents = lowerSchemas(path, text);
        if (contents) {
          return { contents, loader: "ts" };
        }
      },
    );
  },
};
