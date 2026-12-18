/**
 * ESLint rule: no-multi-command-in-handler
 *
 * Enforces docs/react.md ("User or domain event: use a semantic command"):
 * a view event handler should forward the user action to a single semantic
 * ccstate command rather than orchestrating multiple sequential Store writes.
 *
 * Pure single-file AST analysis (no TypeScript type-checker):
 * - Tracks setters returned by `useSet` and `useLoadableSet` imported from
 *   `ccstate-react` / `ccstate-react/experimental` (including aliases and
 *   namespace imports).
 * - Propagates tracked setters across same-file JSX prop forwarding (including
 *   multi-hop destructured, `props.x`, and spread forwarding).
 * - Checks nested callbacks/handlers inside components and hooks along control
 *   flow paths, allowing mutually exclusive `if`/`else`, early `return`/`throw`,
 *   `switch`, and ternary branches.
 */

import { AST_NODE_TYPES, type TSESTree } from "@typescript-eslint/utils";
import { createRule } from "../utils.ts";

type MessageIds = "multipleCommandsInHandler" | "commandInLoop";

type FunctionNode =
  | TSESTree.FunctionDeclaration
  | TSESTree.FunctionExpression
  | TSESTree.ArrowFunctionExpression;

type VisitorKeys = Readonly<Record<string, readonly string[] | undefined>>;

interface CallHit {
  readonly node: TSESTree.CallExpression;
  readonly name: string;
}

interface Violation {
  readonly kind: "sequence" | "loop";
  readonly first: CallHit;
  readonly second: CallHit;
}

interface ExprResult {
  readonly violation: Violation | null;
  readonly call: CallHit | null;
}

type PathState = { readonly call: CallHit | null } | null;

interface StmtResult {
  readonly violation: Violation | null;
  /** `null` when control flow never falls through (always returns/throws/breaks/continues). */
  readonly fallthrough: PathState;
  /** Non-null if any path inside exits the enclosing function via `return`/`throw`. */
  readonly exit: PathState;
  /** Non-null if any path exits the innermost switch/loop via unlabeled `break`. */
  readonly breakOut: PathState;
  /** Non-null if any path jumps to the next iteration via unlabeled `continue`. */
  readonly continueLoop: PathState;
  /** Paths targeting an enclosing labeled statement via `break <label>`. */
  readonly labeledBreaks: ReadonlyMap<string, CallHit | null> | null;
  /** Paths targeting an enclosing labeled loop via `continue <label>`. */
  readonly labeledContinues: ReadonlyMap<string, CallHit | null> | null;
}

type PropSource =
  | { readonly kind: "ident"; readonly name: string }
  | { readonly kind: "prop"; readonly propName: string };

interface JsxPropEdge {
  readonly targetName: string;
  readonly targetProp: string;
  readonly source: PropSource;
}

interface JsxSpreadEdge {
  readonly targetName: string;
  readonly excludedProps: ReadonlySet<string>;
}

interface ComponentInfo {
  readonly name: string | null;
  readonly node: FunctionNode;
  readonly directSetters: Set<string>;
  /** Top-level alias pairs inside render body: `const alias = source`. */
  readonly localAliases: Array<{
    readonly alias: string;
    readonly source: PropSource;
  }>;
  /** Top-level destructured prop bindings: propName -> local identifier names. */
  readonly propToLocals: Map<string, Set<string>>;
  /** Top-level props/rest object names -> prop names already destructured off them. */
  readonly propsObjects: Map<string, ReadonlySet<string>>;
  readonly propEdges: JsxPropEdge[];
  readonly spreadEdges: JsxSpreadEdge[];
  readonly trackedIdents: Set<string>;
  readonly trackedProps: Set<string>;
}

interface TrackedScope {
  readonly idents: ReadonlySet<string>;
  readonly propsObjects: ReadonlyMap<string, ReadonlySet<string>>;
}

interface RenderScope {
  readonly shadowed: ReadonlySet<string>;
  readonly aliases: ReadonlyMap<string, PropSource>;
  readonly propsObjects: ReadonlyMap<string, ReadonlySet<string>>;
}

interface HookBindings {
  readonly useSetIds: ReadonlySet<string>;
  readonly useLoadableSetIds: ReadonlySet<string>;
  readonly namespaces: ReadonlySet<string>;
}

const CCSTATE_REACT_MODULES = new Set([
  "ccstate-react",
  "ccstate-react/experimental",
]);

function isFunctionNode(node: TSESTree.Node): node is FunctionNode {
  return (
    node.type === AST_NODE_TYPES.FunctionDeclaration ||
    node.type === AST_NODE_TYPES.FunctionExpression ||
    node.type === AST_NODE_TYPES.ArrowFunctionExpression
  );
}

function isLoopStatement(node: TSESTree.Statement): boolean {
  return (
    node.type === AST_NODE_TYPES.ForStatement ||
    node.type === AST_NODE_TYPES.ForInStatement ||
    node.type === AST_NODE_TYPES.ForOfStatement ||
    node.type === AST_NODE_TYPES.WhileStatement ||
    node.type === AST_NODE_TYPES.DoWhileStatement
  );
}

function getPropertyKeyName(node: TSESTree.Node): string | null {
  if (node.type === AST_NODE_TYPES.Identifier) {
    return node.name;
  }
  if (node.type === AST_NODE_TYPES.Literal && typeof node.value === "string") {
    return node.value;
  }
  return null;
}

function isTypeWrapper(node: TSESTree.Node): boolean {
  return (
    node.type === AST_NODE_TYPES.TSAsExpression ||
    node.type === AST_NODE_TYPES.TSSatisfiesExpression ||
    node.type === AST_NODE_TYPES.TSNonNullExpression ||
    node.type === AST_NODE_TYPES.TSTypeAssertion
  );
}

function unwrapExpression(expr: TSESTree.Expression): TSESTree.Expression {
  let current = expr;
  while (
    current.type === AST_NODE_TYPES.TSAsExpression ||
    current.type === AST_NODE_TYPES.TSSatisfiesExpression ||
    current.type === AST_NODE_TYPES.TSNonNullExpression ||
    current.type === AST_NODE_TYPES.TSTypeAssertion ||
    current.type === AST_NODE_TYPES.ChainExpression
  ) {
    current = current.expression;
  }
  return current;
}

function unwrapPattern(
  pattern: TSESTree.Parameter,
): TSESTree.BindingName | null {
  let current: TSESTree.Node = pattern;
  if (current.type === AST_NODE_TYPES.AssignmentPattern) {
    current = current.left;
  }
  if (
    current.type === AST_NODE_TYPES.Identifier ||
    current.type === AST_NODE_TYPES.ObjectPattern ||
    current.type === AST_NODE_TYPES.ArrayPattern
  ) {
    return current;
  }
  return null;
}

function isReactWrapperCall(
  parent: TSESTree.Node,
  child: TSESTree.Node,
): boolean {
  if (
    parent.type !== AST_NODE_TYPES.CallExpression ||
    parent.arguments[0] !== child
  ) {
    return false;
  }
  const { callee } = parent;
  if (callee.type === AST_NODE_TYPES.Identifier) {
    return callee.name === "memo" || callee.name === "forwardRef";
  }
  if (
    callee.type === AST_NODE_TYPES.MemberExpression &&
    !callee.computed &&
    callee.object.type === AST_NODE_TYPES.Identifier &&
    callee.object.name === "React" &&
    callee.property.type === AST_NODE_TYPES.Identifier
  ) {
    return (
      callee.property.name === "memo" || callee.property.name === "forwardRef"
    );
  }
  return false;
}

function isComponentOrHookName(name: string): boolean {
  return /^[A-Z]/u.test(name) || /^use[A-Z]/u.test(name);
}

function resolveComponentOrHookName(
  node: FunctionNode,
  isTsxFile: boolean,
): { readonly isTarget: boolean; readonly name: string | null } {
  if (node.type === AST_NODE_TYPES.FunctionDeclaration) {
    if (node.id && isComponentOrHookName(node.id.name)) {
      return { isTarget: true, name: node.id.name };
    }
    if (
      isTsxFile &&
      node.parent?.type === AST_NODE_TYPES.ExportDefaultDeclaration
    ) {
      return { isTarget: true, name: node.id?.name ?? null };
    }
    return { isTarget: false, name: null };
  }

  let child: TSESTree.Node = node;
  let current: TSESTree.Node | undefined = node.parent;
  while (
    current &&
    (isReactWrapperCall(current, child) || isTypeWrapper(current))
  ) {
    child = current;
    current = current.parent;
  }

  if (
    current?.type === AST_NODE_TYPES.VariableDeclarator &&
    current.id.type === AST_NODE_TYPES.Identifier &&
    isComponentOrHookName(current.id.name)
  ) {
    return { isTarget: true, name: current.id.name };
  }

  if (isTsxFile && current?.type === AST_NODE_TYPES.ExportDefaultDeclaration) {
    return { isTarget: true, name: null };
  }

  return { isTarget: false, name: null };
}

function collectHookBindings(program: TSESTree.Program): HookBindings {
  const useSetIds = new Set<string>();
  const useLoadableSetIds = new Set<string>();
  const namespaces = new Set<string>();

  for (const stmt of program.body) {
    if (
      stmt.type !== AST_NODE_TYPES.ImportDeclaration ||
      stmt.importKind === "type" ||
      !CCSTATE_REACT_MODULES.has(stmt.source.value)
    ) {
      continue;
    }
    for (const spec of stmt.specifiers) {
      if (spec.type === AST_NODE_TYPES.ImportSpecifier) {
        if (spec.importKind === "type") {
          continue;
        }
        const imported = getPropertyKeyName(spec.imported);
        if (imported === "useSet") {
          useSetIds.add(spec.local.name);
        } else if (imported === "useLoadableSet") {
          useLoadableSetIds.add(spec.local.name);
        }
      } else if (spec.type === AST_NODE_TYPES.ImportNamespaceSpecifier) {
        namespaces.add(spec.local.name);
      }
    }
  }

  return { useSetIds, useLoadableSetIds, namespaces };
}

function classifyHookCall(
  expr: TSESTree.Expression,
  hooks: HookBindings,
  shadowedHooks: ReadonlySet<string>,
): "useSet" | "useLoadableSet" | null {
  const unwrapped = unwrapExpression(expr);
  if (unwrapped.type !== AST_NODE_TYPES.CallExpression) {
    return null;
  }
  const { callee } = unwrapped;
  if (callee.type === AST_NODE_TYPES.Identifier) {
    if (shadowedHooks.has(callee.name)) {
      return null;
    }
    if (hooks.useSetIds.has(callee.name)) {
      return "useSet";
    }
    if (hooks.useLoadableSetIds.has(callee.name)) {
      return "useLoadableSet";
    }
    return null;
  }
  if (
    callee.type === AST_NODE_TYPES.MemberExpression &&
    !callee.computed &&
    callee.object.type === AST_NODE_TYPES.Identifier &&
    !shadowedHooks.has(callee.object.name) &&
    hooks.namespaces.has(callee.object.name) &&
    callee.property.type === AST_NODE_TYPES.Identifier
  ) {
    if (callee.property.name === "useSet") {
      return "useSet";
    }
    if (callee.property.name === "useLoadableSet") {
      return "useLoadableSet";
    }
  }
  return null;
}

function extractPatternIdentifiers(
  pattern: TSESTree.Node,
  out: Set<string>,
): void {
  switch (pattern.type) {
    case AST_NODE_TYPES.Identifier: {
      out.add(pattern.name);
      return;
    }
    case AST_NODE_TYPES.AssignmentPattern: {
      extractPatternIdentifiers(pattern.left, out);
      return;
    }
    case AST_NODE_TYPES.RestElement: {
      extractPatternIdentifiers(pattern.argument, out);
      return;
    }
    case AST_NODE_TYPES.ObjectPattern: {
      for (const prop of pattern.properties) {
        if (prop.type === AST_NODE_TYPES.RestElement) {
          extractPatternIdentifiers(prop.argument, out);
        } else {
          extractPatternIdentifiers(prop.value, out);
        }
      }
      return;
    }
    case AST_NODE_TYPES.ArrayPattern: {
      for (const elem of pattern.elements) {
        if (elem) {
          extractPatternIdentifiers(elem, out);
        }
      }
      return;
    }
    default: {
      return;
    }
  }
}

interface DestructuredProps {
  readonly propBindings: Array<{
    readonly propName: string;
    readonly localName: string;
  }>;
  readonly destructuredNames: Set<string>;
  readonly restName: string | null;
}

function parseObjectPatternProps(
  pattern: TSESTree.ObjectPattern,
  parentExcluded: ReadonlySet<string>,
): DestructuredProps {
  const propBindings: Array<{
    readonly propName: string;
    readonly localName: string;
  }> = [];
  const destructuredNames = new Set(parentExcluded);
  let restName: string | null = null;

  for (const prop of pattern.properties) {
    if (prop.type === AST_NODE_TYPES.RestElement) {
      if (prop.argument.type === AST_NODE_TYPES.Identifier) {
        restName = prop.argument.name;
      }
      continue;
    }
    if (prop.computed && prop.key.type !== AST_NODE_TYPES.Literal) {
      continue;
    }
    const propName = getPropertyKeyName(prop.key);
    if (!propName) {
      continue;
    }
    destructuredNames.add(propName);
    if (parentExcluded.has(propName)) {
      continue;
    }
    let valueNode: TSESTree.Node = prop.value;
    if (valueNode.type === AST_NODE_TYPES.AssignmentPattern) {
      valueNode = valueNode.left;
    }
    if (valueNode.type === AST_NODE_TYPES.Identifier) {
      propBindings.push({ propName, localName: valueNode.name });
    }
  }

  return { propBindings, destructuredNames, restName };
}

function visitChildren(
  node: TSESTree.Node,
  visitorKeys: VisitorKeys,
  visit: (child: TSESTree.Node) => void,
): void {
  const keys = visitorKeys[node.type];
  if (!keys) {
    return;
  }
  const record = node as unknown as Record<string, unknown>;
  for (const key of keys) {
    const value = record[key];
    if (!value) {
      continue;
    }
    if (Array.isArray(value)) {
      for (const item of value) {
        if (item && typeof item === "object" && "type" in item) {
          visit(item as TSESTree.Node);
        }
      }
    } else if (typeof value === "object" && "type" in value) {
      visit(value as TSESTree.Node);
    }
  }
}

function resolvePropSource(
  expr: TSESTree.Expression,
  scope: RenderScope,
): PropSource | null {
  const unwrapped = unwrapExpression(expr);
  if (unwrapped.type === AST_NODE_TYPES.Identifier) {
    const aliasSource = scope.aliases.get(unwrapped.name);
    if (aliasSource) {
      return aliasSource;
    }
    if (scope.shadowed.has(unwrapped.name)) {
      return null;
    }
    return { kind: "ident", name: unwrapped.name };
  }
  if (
    unwrapped.type === AST_NODE_TYPES.MemberExpression &&
    (!unwrapped.computed ||
      unwrapped.property.type === AST_NODE_TYPES.Literal) &&
    unwrapped.object.type === AST_NODE_TYPES.Identifier
  ) {
    const excluded = scope.propsObjects.get(unwrapped.object.name);
    if (!excluded) {
      return null;
    }
    const propName = getPropertyKeyName(unwrapped.property);
    if (propName && !excluded.has(propName)) {
      return { kind: "prop", propName };
    }
  }
  return null;
}

function collectFunctionScopeNames(
  fn: FunctionNode,
  visitorKeys: VisitorKeys,
): Set<string> {
  const names = new Set<string>();
  for (const param of fn.params) {
    extractPatternIdentifiers(param, names);
  }
  if (fn.type === AST_NODE_TYPES.FunctionExpression && fn.id) {
    names.add(fn.id.name);
  }

  function scanHoistedVars(node: TSESTree.Node): void {
    if (node !== fn.body && isFunctionNode(node)) {
      return;
    }
    if (
      node.type === AST_NODE_TYPES.VariableDeclaration &&
      node.kind === "var"
    ) {
      for (const decl of node.declarations) {
        extractPatternIdentifiers(decl.id, names);
      }
    }
    visitChildren(node, visitorKeys, scanHoistedVars);
  }

  scanHoistedVars(fn.body);
  return names;
}

function collectBlockDeclaredNames(
  stmts: readonly TSESTree.Statement[],
): Set<string> {
  const names = new Set<string>();
  for (const stmt of stmts) {
    if (
      stmt.type === AST_NODE_TYPES.VariableDeclaration &&
      stmt.kind !== "var"
    ) {
      for (const decl of stmt.declarations) {
        extractPatternIdentifiers(decl.id, names);
      }
    } else if (
      (stmt.type === AST_NODE_TYPES.FunctionDeclaration ||
        stmt.type === AST_NODE_TYPES.ClassDeclaration) &&
      stmt.id
    ) {
      names.add(stmt.id.name);
    }
  }
  return names;
}

function shadowRenderScope(
  base: RenderScope,
  names: ReadonlySet<string>,
): RenderScope {
  if (names.size === 0) {
    return base;
  }
  const shadowed = new Set(base.shadowed);
  let aliases = base.aliases;
  let propsObjects = base.propsObjects;
  let aliasesCloned = false;
  let propsCloned = false;

  for (const name of names) {
    shadowed.add(name);
    if (aliases.has(name)) {
      if (!aliasesCloned) {
        aliases = new Map(aliases);
        aliasesCloned = true;
      }
      (aliases as Map<string, PropSource>).delete(name);
    }
    if (propsObjects.has(name)) {
      if (!propsCloned) {
        propsObjects = new Map(propsObjects);
        propsCloned = true;
      }
      (propsObjects as Map<string, ReadonlySet<string>>).delete(name);
    }
  }
  return { shadowed, aliases, propsObjects };
}

function extendRenderScopeWithBlock(
  base: RenderScope,
  stmts: readonly TSESTree.Statement[],
): RenderScope {
  const declared = collectBlockDeclaredNames(stmts);
  if (declared.size === 0) {
    return base;
  }
  const shadowed = new Set(base.shadowed);
  const aliases = new Map(base.aliases);
  const propsObjects = new Map(base.propsObjects);

  for (const name of declared) {
    shadowed.add(name);
    aliases.delete(name);
    propsObjects.delete(name);
  }

  for (const stmt of stmts) {
    if (
      stmt.type !== AST_NODE_TYPES.VariableDeclaration ||
      stmt.kind !== "const"
    ) {
      continue;
    }
    for (const decl of stmt.declarations) {
      if (!decl.init) {
        continue;
      }
      const curScope: RenderScope = { shadowed, aliases, propsObjects };
      if (decl.id.type === AST_NODE_TYPES.ObjectPattern) {
        const init = unwrapExpression(decl.init);
        if (init.type === AST_NODE_TYPES.Identifier) {
          const excluded = propsObjects.get(init.name);
          if (excluded) {
            const parsed = parseObjectPatternProps(decl.id, excluded);
            for (const { propName, localName } of parsed.propBindings) {
              aliases.set(localName, { kind: "prop", propName });
            }
            if (parsed.restName) {
              propsObjects.set(parsed.restName, parsed.destructuredNames);
            }
          }
        }
      } else if (decl.id.type === AST_NODE_TYPES.Identifier) {
        const init = unwrapExpression(decl.init);
        if (
          init.type === AST_NODE_TYPES.Identifier &&
          propsObjects.has(init.name)
        ) {
          propsObjects.set(decl.id.name, propsObjects.get(init.name)!);
          continue;
        }
        const source = resolvePropSource(decl.init, curScope);
        if (source) {
          aliases.set(decl.id.name, source);
        }
      }
    }
  }

  return { shadowed, aliases, propsObjects };
}

function buildComponentInfo(
  node: FunctionNode,
  name: string | null,
  hooks: HookBindings,
  isTsxFile: boolean,
  visitorKeys: VisitorKeys,
): ComponentInfo {
  const directSetters = new Set<string>();
  const localAliases: Array<{
    readonly alias: string;
    readonly source: PropSource;
  }> = [];
  const propToLocals = new Map<string, Set<string>>();
  const propsObjects = new Map<string, ReadonlySet<string>>();

  const paramNames = new Set<string>();
  for (const param of node.params) {
    extractPatternIdentifiers(param, paramNames);
  }

  const firstParam = node.params[0];
  if (firstParam) {
    const binding = unwrapPattern(firstParam);
    if (binding?.type === AST_NODE_TYPES.ObjectPattern) {
      const parsed = parseObjectPatternProps(binding, new Set());
      for (const { propName, localName } of parsed.propBindings) {
        let locals = propToLocals.get(propName);
        if (!locals) {
          locals = new Set();
          propToLocals.set(propName, locals);
        }
        locals.add(localName);
      }
      if (parsed.restName) {
        propsObjects.set(parsed.restName, parsed.destructuredNames);
      }
    } else if (binding?.type === AST_NODE_TYPES.Identifier) {
      propsObjects.set(binding.name, new Set());
    }
  }

  const rootRenderScope: RenderScope = {
    shadowed: new Set(),
    aliases: new Map(),
    propsObjects,
  };

  // Collect component-scope hook bindings, props destructuring, and aliases
  // strictly from top-level statements of the component/hook body.
  if (node.body.type === AST_NODE_TYPES.BlockStatement) {
    const topLevelShadowedHooks = new Set(paramNames);
    for (const stmt of node.body.body) {
      if (stmt.type !== AST_NODE_TYPES.VariableDeclaration) {
        continue;
      }
      for (const decl of stmt.declarations) {
        if (!decl.init) {
          continue;
        }
        const hookKind = classifyHookCall(
          decl.init,
          hooks,
          topLevelShadowedHooks,
        );
        if (
          hookKind === "useSet" &&
          decl.id.type === AST_NODE_TYPES.Identifier
        ) {
          directSetters.add(decl.id.name);
        } else if (
          hookKind === "useLoadableSet" &&
          decl.id.type === AST_NODE_TYPES.ArrayPattern
        ) {
          const setterElem = decl.id.elements[1];
          if (setterElem?.type === AST_NODE_TYPES.Identifier) {
            directSetters.add(setterElem.name);
          } else if (
            setterElem?.type === AST_NODE_TYPES.AssignmentPattern &&
            setterElem.left.type === AST_NODE_TYPES.Identifier
          ) {
            directSetters.add(setterElem.left.name);
          }
        } else if (decl.id.type === AST_NODE_TYPES.ObjectPattern) {
          const init = unwrapExpression(decl.init);
          if (init.type === AST_NODE_TYPES.Identifier) {
            const excluded = propsObjects.get(init.name);
            if (excluded) {
              const parsed = parseObjectPatternProps(decl.id, excluded);
              for (const { propName, localName } of parsed.propBindings) {
                let locals = propToLocals.get(propName);
                if (!locals) {
                  locals = new Set();
                  propToLocals.set(propName, locals);
                }
                locals.add(localName);
              }
              if (parsed.restName) {
                propsObjects.set(parsed.restName, parsed.destructuredNames);
              }
            }
          }
        } else if (
          stmt.kind === "const" &&
          decl.id.type === AST_NODE_TYPES.Identifier
        ) {
          const init = unwrapExpression(decl.init);
          if (
            init.type === AST_NODE_TYPES.Identifier &&
            propsObjects.has(init.name)
          ) {
            propsObjects.set(decl.id.name, propsObjects.get(init.name)!);
            continue;
          }
          const source = resolvePropSource(decl.init, rootRenderScope);
          if (source) {
            localAliases.push({ alias: decl.id.name, source });
          }
        }
      }
    }
  }

  const propEdges: JsxPropEdge[] = [];
  const spreadEdges: JsxSpreadEdge[] = [];

  // Walk the render tree with lexical shadowing to collect same-file JSX prop
  // and spread edges (including inside `.map(...)` callbacks and inner blocks).
  function scanJsxEdges(current: TSESTree.Node, scope: RenderScope): void {
    if (current !== node && isFunctionNode(current)) {
      if (resolveComponentOrHookName(current, isTsxFile).isTarget) {
        return;
      }
      const fnNames = collectFunctionScopeNames(current, visitorKeys);
      scanJsxEdges(current.body, shadowRenderScope(scope, fnNames));
      return;
    }

    let nextScope = scope;
    if (
      current !== node.body &&
      current.type === AST_NODE_TYPES.BlockStatement
    ) {
      nextScope = extendRenderScopeWithBlock(scope, current.body);
    } else if (current.type === AST_NODE_TYPES.SwitchStatement) {
      nextScope = extendRenderScopeWithBlock(
        scope,
        current.cases.flatMap((c) => c.consequent),
      );
    } else if (current.type === AST_NODE_TYPES.CatchClause && current.param) {
      const names = new Set<string>();
      extractPatternIdentifiers(current.param, names);
      nextScope = shadowRenderScope(scope, names);
    } else if (
      current.type === AST_NODE_TYPES.ForStatement &&
      current.init?.type === AST_NODE_TYPES.VariableDeclaration &&
      current.init.kind !== "var"
    ) {
      const names = new Set<string>();
      for (const d of current.init.declarations) {
        extractPatternIdentifiers(d.id, names);
      }
      nextScope = shadowRenderScope(scope, names);
    } else if (
      (current.type === AST_NODE_TYPES.ForInStatement ||
        current.type === AST_NODE_TYPES.ForOfStatement) &&
      current.left.type === AST_NODE_TYPES.VariableDeclaration &&
      current.left.kind !== "var"
    ) {
      const names = new Set<string>();
      for (const d of current.left.declarations) {
        extractPatternIdentifiers(d.id, names);
      }
      nextScope = shadowRenderScope(scope, names);
    }

    if (
      current.type === AST_NODE_TYPES.JSXOpeningElement &&
      current.name.type === AST_NODE_TYPES.JSXIdentifier &&
      /^[A-Z]/u.test(current.name.name)
    ) {
      const targetName = current.name.name;
      for (const attr of current.attributes) {
        if (
          attr.type === AST_NODE_TYPES.JSXAttribute &&
          attr.name.type === AST_NODE_TYPES.JSXIdentifier &&
          attr.value?.type === AST_NODE_TYPES.JSXExpressionContainer &&
          attr.value.expression.type !== AST_NODE_TYPES.JSXEmptyExpression
        ) {
          const source = resolvePropSource(attr.value.expression, nextScope);
          if (source) {
            propEdges.push({
              targetName,
              targetProp: attr.name.name,
              source,
            });
          }
        } else if (attr.type === AST_NODE_TYPES.JSXSpreadAttribute) {
          const arg = unwrapExpression(attr.argument);
          if (arg.type === AST_NODE_TYPES.Identifier) {
            const excludedProps = nextScope.propsObjects.get(arg.name);
            if (excludedProps) {
              spreadEdges.push({ targetName, excludedProps });
            }
          }
        }
      }
    }

    visitChildren(current, visitorKeys, (child) => {
      scanJsxEdges(child, nextScope);
    });
  }

  scanJsxEdges(node.body, rootRenderScope);

  return {
    name,
    node,
    directSetters,
    localAliases,
    propToLocals,
    propsObjects,
    propEdges,
    spreadEdges,
    trackedIdents: new Set(directSetters),
    trackedProps: new Set<string>(),
  };
}

function propagateAliases(info: ComponentInfo): boolean {
  let changed = false;
  for (const { alias, source } of info.localAliases) {
    if (info.trackedIdents.has(alias)) {
      continue;
    }
    const matched =
      source.kind === "ident"
        ? info.trackedIdents.has(source.name)
        : info.trackedProps.has(source.propName);
    if (matched) {
      info.trackedIdents.add(alias);
      changed = true;
    }
  }
  return changed;
}

function markTrackedProp(info: ComponentInfo, propName: string): boolean {
  let changed = false;
  if (!info.trackedProps.has(propName)) {
    info.trackedProps.add(propName);
    changed = true;
  }
  const locals = info.propToLocals.get(propName);
  if (locals) {
    for (const local of locals) {
      if (!info.trackedIdents.has(local)) {
        info.trackedIdents.add(local);
        changed = true;
      }
    }
  }
  if (changed) {
    propagateAliases(info);
  }
  return changed;
}

function propagateSameFileProps(components: readonly ComponentInfo[]): void {
  const byName = new Map<string, ComponentInfo[]>();
  for (const comp of components) {
    propagateAliases(comp);
    if (!comp.name) {
      continue;
    }
    let list = byName.get(comp.name);
    if (!list) {
      list = [];
      byName.set(comp.name, list);
    }
    list.push(comp);
  }

  let changed = true;
  while (changed) {
    changed = false;
    for (const comp of components) {
      if (propagateAliases(comp)) {
        changed = true;
      }
      for (const edge of comp.propEdges) {
        const isTracked =
          edge.source.kind === "ident"
            ? comp.trackedIdents.has(edge.source.name)
            : comp.trackedProps.has(edge.source.propName);
        if (!isTracked) {
          continue;
        }
        const targets = byName.get(edge.targetName);
        if (!targets) {
          continue;
        }
        for (const target of targets) {
          if (markTrackedProp(target, edge.targetProp)) {
            changed = true;
          }
        }
      }
      for (const spread of comp.spreadEdges) {
        if (comp.trackedProps.size === 0) {
          continue;
        }
        const targets = byName.get(spread.targetName);
        if (!targets) {
          continue;
        }
        for (const propName of comp.trackedProps) {
          if (spread.excludedProps.has(propName)) {
            continue;
          }
          for (const target of targets) {
            if (markTrackedProp(target, propName)) {
              changed = true;
            }
          }
        }
      }
    }
  }
}

function shadowTrackedScope(
  scope: TrackedScope,
  names: ReadonlySet<string>,
): TrackedScope {
  if (names.size === 0) {
    return scope;
  }
  let idents: Set<string> | null = null;
  let propsObjects: Map<string, ReadonlySet<string>> | null = null;

  for (const name of names) {
    if (scope.idents.has(name)) {
      idents ??= new Set(scope.idents);
      idents.delete(name);
    }
    if (scope.propsObjects.has(name)) {
      propsObjects ??= new Map(scope.propsObjects);
      propsObjects.delete(name);
    }
  }

  if (!idents && !propsObjects) {
    return scope;
  }
  return {
    idents: idents ?? scope.idents,
    propsObjects: propsObjects ?? scope.propsObjects,
  };
}

function shadowTrackedScopeWithPattern(
  scope: TrackedScope,
  pattern: TSESTree.Node | null | undefined,
): TrackedScope {
  if (!pattern) {
    return scope;
  }
  const names = new Set<string>();
  extractPatternIdentifiers(pattern, names);
  return shadowTrackedScope(scope, names);
}

function shadowTrackedScopeWithLoopDecl(
  scope: TrackedScope,
  decl: TSESTree.Node | null | undefined,
): TrackedScope {
  if (
    decl?.type === AST_NODE_TYPES.VariableDeclaration &&
    decl.kind !== "var"
  ) {
    const names = new Set<string>();
    for (const d of decl.declarations) {
      extractPatternIdentifiers(d.id, names);
    }
    return shadowTrackedScope(scope, names);
  }
  return scope;
}

function extendTrackedScopeWithBlock(
  scope: TrackedScope,
  stmts: readonly TSESTree.Statement[],
  trackedProps: ReadonlySet<string>,
): TrackedScope {
  const declared = collectBlockDeclaredNames(stmts);
  if (declared.size === 0) {
    return scope;
  }

  const afterShadow = shadowTrackedScope(scope, declared);
  let idents: Set<string> | null = null;
  let propsObjects: Map<string, ReadonlySet<string>> | null = null;

  const currentIdents = (): ReadonlySet<string> => idents ?? afterShadow.idents;
  const currentProps = (): ReadonlyMap<string, ReadonlySet<string>> =>
    propsObjects ?? afterShadow.propsObjects;

  for (const stmt of stmts) {
    if (
      stmt.type !== AST_NODE_TYPES.VariableDeclaration ||
      stmt.kind !== "const"
    ) {
      continue;
    }
    for (const decl of stmt.declarations) {
      if (!decl.init) {
        continue;
      }
      const init = unwrapExpression(decl.init);
      if (
        decl.id.type === AST_NODE_TYPES.ObjectPattern &&
        init.type === AST_NODE_TYPES.Identifier
      ) {
        const excluded = currentProps().get(init.name);
        if (!excluded) {
          continue;
        }
        const parsed = parseObjectPatternProps(decl.id, excluded);
        for (const { propName, localName } of parsed.propBindings) {
          if (trackedProps.has(propName)) {
            idents ??= new Set(afterShadow.idents);
            idents.add(localName);
          }
        }
        if (parsed.restName) {
          propsObjects ??= new Map(afterShadow.propsObjects);
          propsObjects.set(parsed.restName, parsed.destructuredNames);
        }
      } else if (decl.id.type === AST_NODE_TYPES.Identifier) {
        if (init.type === AST_NODE_TYPES.Identifier) {
          if (currentIdents().has(init.name)) {
            idents ??= new Set(afterShadow.idents);
            idents.add(decl.id.name);
          } else if (currentProps().has(init.name)) {
            propsObjects ??= new Map(afterShadow.propsObjects);
            propsObjects.set(decl.id.name, currentProps().get(init.name)!);
          }
        } else if (
          init.type === AST_NODE_TYPES.MemberExpression &&
          (!init.computed || init.property.type === AST_NODE_TYPES.Literal) &&
          init.object.type === AST_NODE_TYPES.Identifier
        ) {
          const excluded = currentProps().get(init.object.name);
          const propName = excluded ? getPropertyKeyName(init.property) : null;
          if (
            excluded &&
            propName &&
            !excluded.has(propName) &&
            trackedProps.has(propName)
          ) {
            idents ??= new Set(afterShadow.idents);
            idents.add(decl.id.name);
          }
        }
      }
    }
  }

  if (!idents && !propsObjects) {
    return afterShadow;
  }
  return {
    idents: idents ?? afterShadow.idents,
    propsObjects: propsObjects ?? afterShadow.propsObjects,
  };
}

const EMPTY_EXPR: ExprResult = { violation: null, call: null };
const EMPTY_STMT: StmtResult = {
  violation: null,
  fallthrough: { call: null },
  exit: null,
  breakOut: null,
  continueLoop: null,
  labeledBreaks: null,
  labeledContinues: null,
};

function violationResult(violation: Violation): StmtResult {
  return {
    violation,
    fallthrough: null,
    exit: null,
    breakOut: null,
    continueLoop: null,
    labeledBreaks: null,
    labeledContinues: null,
  };
}

function combineCalls(
  first: CallHit | null,
  second: CallHit | null,
): { readonly violation: Violation | null; readonly call: CallHit | null } {
  if (first && second) {
    return {
      violation: { kind: "sequence", first, second },
      call: first,
    };
  }
  return { violation: null, call: first ?? second };
}

function mergeBranchPath(a: PathState, b: PathState): PathState {
  if (a === null) {
    return b;
  }
  if (b === null) {
    return a;
  }
  return { call: a.call ?? b.call };
}

function mergeLabelMap(
  a: ReadonlyMap<string, CallHit | null> | null,
  b: ReadonlyMap<string, CallHit | null> | null,
): ReadonlyMap<string, CallHit | null> | null {
  if (!a || a.size === 0) {
    return b;
  }
  if (!b || b.size === 0) {
    return a;
  }
  const merged = new Map(a);
  for (const [label, call] of b) {
    const existing = merged.get(label) ?? null;
    merged.set(label, existing ?? call);
  }
  return merged;
}

function prependCallToLabelMap(
  prefix: CallHit | null,
  map: ReadonlyMap<string, CallHit | null> | null,
): {
  readonly violation: Violation | null;
  readonly map: ReadonlyMap<string, CallHit | null> | null;
} {
  if (!prefix || !map || map.size === 0) {
    return { violation: null, map };
  }
  const next = new Map<string, CallHit | null>();
  for (const [label, call] of map) {
    if (call) {
      return {
        violation: { kind: "sequence", first: prefix, second: call },
        map: null,
      };
    }
    next.set(label, prefix);
  }
  return { violation: null, map: next };
}

function withoutLabel(
  map: ReadonlyMap<string, CallHit | null> | null,
  label: string,
): ReadonlyMap<string, CallHit | null> | null {
  if (!map || !map.has(label)) {
    return map;
  }
  if (map.size === 1) {
    return null;
  }
  const next = new Map(map);
  next.delete(label);
  return next;
}

function firstAnyCall(res: StmtResult): CallHit | null {
  const direct =
    res.fallthrough?.call ??
    res.exit?.call ??
    res.breakOut?.call ??
    res.continueLoop?.call ??
    null;
  if (direct) {
    return direct;
  }
  if (res.labeledBreaks) {
    for (const call of res.labeledBreaks.values()) {
      if (call) {
        return call;
      }
    }
  }
  if (res.labeledContinues) {
    for (const call of res.labeledContinues.values()) {
      if (call) {
        return call;
      }
    }
  }
  return null;
}

function prependCallToStmt(
  prefix: CallHit | null,
  stmt: StmtResult,
): StmtResult {
  if (stmt.violation || !prefix) {
    return stmt;
  }
  for (const branch of [
    stmt.exit,
    stmt.breakOut,
    stmt.continueLoop,
    stmt.fallthrough,
  ]) {
    if (branch?.call) {
      return violationResult({
        kind: "sequence",
        first: prefix,
        second: branch.call,
      });
    }
  }
  const nextBreaks = prependCallToLabelMap(prefix, stmt.labeledBreaks);
  if (nextBreaks.violation) {
    return violationResult(nextBreaks.violation);
  }
  const nextContinues = prependCallToLabelMap(prefix, stmt.labeledContinues);
  if (nextContinues.violation) {
    return violationResult(nextContinues.violation);
  }
  return {
    violation: null,
    fallthrough: stmt.fallthrough ? { call: prefix } : null,
    exit: stmt.exit ? { call: prefix } : null,
    breakOut: stmt.breakOut ? { call: prefix } : null,
    continueLoop: stmt.continueLoop ? { call: prefix } : null,
    labeledBreaks: nextBreaks.map,
    labeledContinues: nextContinues.map,
  };
}

function analyzeHandlerBody(
  fn: FunctionNode,
  trackedProps: ReadonlySet<string>,
  initialScope: TrackedScope,
  visitorKeys: VisitorKeys,
): Violation | null {
  function matchTrackedCall(
    node: TSESTree.CallExpression,
    scope: TrackedScope,
  ): CallHit | null {
    const callee = unwrapExpression(node.callee);
    if (callee.type === AST_NODE_TYPES.Identifier) {
      if (scope.idents.has(callee.name)) {
        return { node, name: callee.name };
      }
      return null;
    }
    if (
      callee.type === AST_NODE_TYPES.MemberExpression &&
      (!callee.computed || callee.property.type === AST_NODE_TYPES.Literal) &&
      callee.object.type === AST_NODE_TYPES.Identifier
    ) {
      const excluded = scope.propsObjects.get(callee.object.name);
      if (!excluded) {
        return null;
      }
      const propName = getPropertyKeyName(callee.property);
      if (propName && !excluded.has(propName) && trackedProps.has(propName)) {
        return { node, name: `${callee.object.name}.${propName}` };
      }
    }
    return null;
  }

  function analyzeExpr(
    node: TSESTree.Node | null | undefined,
    scope: TrackedScope,
  ): ExprResult {
    if (!node || isFunctionNode(node)) {
      return EMPTY_EXPR;
    }

    switch (node.type) {
      case AST_NODE_TYPES.ConditionalExpression: {
        const test = analyzeExpr(node.test, scope);
        if (test.violation) {
          return test;
        }
        const cons = analyzeExpr(node.consequent, scope);
        if (cons.violation) {
          return cons;
        }
        const alt = analyzeExpr(node.alternate, scope);
        if (alt.violation) {
          return alt;
        }
        const leftPath = combineCalls(test.call, cons.call);
        if (leftPath.violation) {
          return leftPath;
        }
        const rightPath = combineCalls(test.call, alt.call);
        if (rightPath.violation) {
          return rightPath;
        }
        return { violation: null, call: leftPath.call ?? rightPath.call };
      }

      case AST_NODE_TYPES.CallExpression: {
        let cur: CallHit | null = null;
        const calleeRes = analyzeExpr(node.callee, scope);
        if (calleeRes.violation) {
          return calleeRes;
        }
        cur = calleeRes.call;

        for (const arg of node.arguments) {
          const argRes = analyzeExpr(arg, scope);
          if (argRes.violation) {
            return argRes;
          }
          const combined = combineCalls(cur, argRes.call);
          if (combined.violation) {
            return combined;
          }
          cur = combined.call;
        }

        const selfHit = matchTrackedCall(node, scope);
        if (selfHit) {
          return combineCalls(cur, selfHit);
        }
        return { violation: null, call: cur };
      }

      default: {
        let cur: CallHit | null = null;
        let foundViolation: Violation | null = null;
        visitChildren(node, visitorKeys, (child) => {
          if (foundViolation) {
            return;
          }
          const childRes = analyzeExpr(child, scope);
          if (childRes.violation) {
            foundViolation = childRes.violation;
            return;
          }
          const combined = combineCalls(cur, childRes.call);
          if (combined.violation) {
            foundViolation = combined.violation;
            return;
          }
          cur = combined.call;
        });
        return { violation: foundViolation, call: cur };
      }
    }
  }

  function analyzeStmtList(
    stmts: readonly TSESTree.Statement[],
    scope: TrackedScope,
  ): StmtResult {
    const blockScope = extendTrackedScopeWithBlock(scope, stmts, trackedProps);
    let curCall: CallHit | null = null;
    let reachable = true;
    let exit: PathState = null;
    let breakOut: PathState = null;
    let continueLoop: PathState = null;
    let labeledBreaks: ReadonlyMap<string, CallHit | null> | null = null;
    let labeledContinues: ReadonlyMap<string, CallHit | null> | null = null;

    for (const stmt of stmts) {
      if (!reachable) {
        break;
      }
      const res = analyzeStmt(stmt, blockScope);
      if (res.violation) {
        return res;
      }
      if (res.exit) {
        const comb = combineCalls(curCall, res.exit.call);
        if (comb.violation) {
          return violationResult(comb.violation);
        }
        exit = mergeBranchPath(exit, { call: comb.call });
      }
      if (res.breakOut) {
        const comb = combineCalls(curCall, res.breakOut.call);
        if (comb.violation) {
          return violationResult(comb.violation);
        }
        breakOut = mergeBranchPath(breakOut, { call: comb.call });
      }
      if (res.continueLoop) {
        const comb = combineCalls(curCall, res.continueLoop.call);
        if (comb.violation) {
          return violationResult(comb.violation);
        }
        continueLoop = mergeBranchPath(continueLoop, { call: comb.call });
      }
      if (res.labeledBreaks) {
        const prep = prependCallToLabelMap(curCall, res.labeledBreaks);
        if (prep.violation) {
          return violationResult(prep.violation);
        }
        labeledBreaks = mergeLabelMap(labeledBreaks, prep.map);
      }
      if (res.labeledContinues) {
        const prep = prependCallToLabelMap(curCall, res.labeledContinues);
        if (prep.violation) {
          return violationResult(prep.violation);
        }
        labeledContinues = mergeLabelMap(labeledContinues, prep.map);
      }
      if (res.fallthrough === null) {
        reachable = false;
      } else {
        const comb = combineCalls(curCall, res.fallthrough.call);
        if (comb.violation) {
          return violationResult(comb.violation);
        }
        curCall = comb.call;
      }
    }

    return {
      violation: null,
      fallthrough: reachable ? { call: curCall } : null,
      exit,
      breakOut,
      continueLoop,
      labeledBreaks,
      labeledContinues,
    };
  }

  function analyzeLoop(args: {
    readonly initExpr?: TSESTree.Node | null;
    readonly testExpr?: TSESTree.Expression | null;
    readonly updateExpr?: TSESTree.Expression | null;
    readonly postTest?: boolean;
    readonly body: TSESTree.Statement;
    readonly scope: TrackedScope;
    readonly labels?: ReadonlySet<string>;
  }): StmtResult {
    const { scope, labels } = args;
    const initRes = analyzeExpr(args.initExpr, scope);
    if (initRes.violation) {
      return violationResult(initRes.violation);
    }
    const testRes = analyzeExpr(args.testExpr, scope);
    if (testRes.violation) {
      return violationResult(testRes.violation);
    }
    const entryRes = args.postTest
      ? initRes
      : combineCalls(initRes.call, testRes.call);
    if (entryRes.violation) {
      return violationResult(entryRes.violation);
    }

    const bodyRes = analyzeStmt(args.body, scope);
    if (bodyRes.violation) {
      return bodyRes;
    }

    const updateRes = analyzeExpr(args.updateExpr, scope);
    if (updateRes.violation) {
      return violationResult(updateRes.violation);
    }

    let matchedBreakOut = bodyRes.breakOut;
    let matchedContinueLoop = bodyRes.continueLoop;
    let remainingBreaks = bodyRes.labeledBreaks;
    let remainingContinues = bodyRes.labeledContinues;

    if (labels) {
      for (const label of labels) {
        if (remainingBreaks?.has(label)) {
          matchedBreakOut = mergeBranchPath(matchedBreakOut, {
            call: remainingBreaks.get(label) ?? null,
          });
          remainingBreaks = withoutLabel(remainingBreaks, label);
        }
        if (remainingContinues?.has(label)) {
          matchedContinueLoop = mergeBranchPath(matchedContinueLoop, {
            call: remainingContinues.get(label) ?? null,
          });
          remainingContinues = withoutLabel(remainingContinues, label);
        }
      }
    }

    // Any path that loops back (fallthrough or continue) evaluates test/body/update
    // across multiple iterations; any tracked call on that cycle fires repeatedly.
    const nextIterPath = mergeBranchPath(
      bodyRes.fallthrough,
      matchedContinueLoop,
    );
    if (nextIterPath) {
      const testAndBody = args.postTest
        ? combineCalls(nextIterPath.call, testRes.call)
        : combineCalls(testRes.call, nextIterPath.call);
      if (testAndBody.violation) {
        return violationResult(testAndBody.violation);
      }
      const iterCombined = combineCalls(testAndBody.call, updateRes.call);
      if (iterCombined.violation) {
        return violationResult(iterCombined.violation);
      }
      if (iterCombined.call) {
        return violationResult({
          kind: "loop",
          first: iterCombined.call,
          second: iterCombined.call,
        });
      }
    }

    // First-iteration exits combine with entry calls.
    const entryCall = entryRes.call;
    if (matchedBreakOut) {
      const comb = combineCalls(entryCall, matchedBreakOut.call);
      if (comb.violation) {
        return violationResult(comb.violation);
      }
    }
    if (bodyRes.exit) {
      const comb = combineCalls(entryCall, bodyRes.exit.call);
      if (comb.violation) {
        return violationResult(comb.violation);
      }
    }
    const outerBreaks = prependCallToLabelMap(entryCall, remainingBreaks);
    if (outerBreaks.violation) {
      return violationResult(outerBreaks.violation);
    }
    const outerContinues = prependCallToLabelMap(entryCall, remainingContinues);
    if (outerContinues.violation) {
      return violationResult(outerContinues.violation);
    }

    // For do..while whose body always exits via break/return/jump, normal post-test
    // termination is unreachable; otherwise normal termination carries entryCall.
    const normalTermination: PathState =
      args.postTest && nextIterPath === null ? null : { call: entryCall };
    const postLoopFallthrough = mergeBranchPath(
      normalTermination,
      matchedBreakOut ? { call: entryCall ?? matchedBreakOut.call } : null,
    );

    return {
      violation: null,
      fallthrough: postLoopFallthrough,
      exit: bodyRes.exit ? { call: entryCall ?? bodyRes.exit.call } : null,
      breakOut: null,
      continueLoop: null,
      labeledBreaks: outerBreaks.map,
      labeledContinues: outerContinues.map,
    };
  }

  function analyzeLoopStmt(
    stmt: TSESTree.Statement,
    scope: TrackedScope,
    labels?: ReadonlySet<string>,
  ): StmtResult {
    switch (stmt.type) {
      case AST_NODE_TYPES.ForStatement: {
        const loopScope = shadowTrackedScopeWithLoopDecl(scope, stmt.init);
        return analyzeLoop({
          initExpr: stmt.init,
          testExpr: stmt.test,
          updateExpr: stmt.update,
          body: stmt.body,
          scope: loopScope,
          labels,
        });
      }
      case AST_NODE_TYPES.ForInStatement:
      case AST_NODE_TYPES.ForOfStatement: {
        const loopScope = shadowTrackedScopeWithLoopDecl(scope, stmt.left);
        return analyzeLoop({
          initExpr: stmt.right,
          body: stmt.body,
          scope: loopScope,
          labels,
        });
      }
      case AST_NODE_TYPES.WhileStatement: {
        return analyzeLoop({
          testExpr: stmt.test,
          body: stmt.body,
          scope,
          labels,
        });
      }
      case AST_NODE_TYPES.DoWhileStatement: {
        return analyzeLoop({
          testExpr: stmt.test,
          postTest: true,
          body: stmt.body,
          scope,
          labels,
        });
      }
      default: {
        return EMPTY_STMT;
      }
    }
  }

  function analyzeStmt(
    stmt: TSESTree.Statement,
    scope: TrackedScope,
  ): StmtResult {
    switch (stmt.type) {
      case AST_NODE_TYPES.BlockStatement: {
        return analyzeStmtList(stmt.body, scope);
      }

      case AST_NODE_TYPES.EmptyStatement:
      case AST_NODE_TYPES.FunctionDeclaration:
      case AST_NODE_TYPES.TSTypeAliasDeclaration:
      case AST_NODE_TYPES.TSInterfaceDeclaration: {
        return EMPTY_STMT;
      }

      case AST_NODE_TYPES.ExpressionStatement: {
        const res = analyzeExpr(stmt.expression, scope);
        if (res.violation) {
          return violationResult(res.violation);
        }
        return { ...EMPTY_STMT, fallthrough: { call: res.call } };
      }

      case AST_NODE_TYPES.VariableDeclaration: {
        let cur: CallHit | null = null;
        for (const decl of stmt.declarations) {
          for (const part of [decl.init, decl.id]) {
            const res = analyzeExpr(part, scope);
            if (res.violation) {
              return violationResult(res.violation);
            }
            const comb = combineCalls(cur, res.call);
            if (comb.violation) {
              return violationResult(comb.violation);
            }
            cur = comb.call;
          }
        }
        return { ...EMPTY_STMT, fallthrough: { call: cur } };
      }

      case AST_NODE_TYPES.ReturnStatement:
      case AST_NODE_TYPES.ThrowStatement: {
        const res = analyzeExpr(stmt.argument, scope);
        if (res.violation) {
          return violationResult(res.violation);
        }
        return {
          ...EMPTY_STMT,
          fallthrough: null,
          exit: { call: res.call },
        };
      }

      case AST_NODE_TYPES.BreakStatement: {
        return {
          ...EMPTY_STMT,
          fallthrough: null,
          breakOut: stmt.label ? null : { call: null },
          labeledBreaks: stmt.label ? new Map([[stmt.label.name, null]]) : null,
        };
      }

      case AST_NODE_TYPES.ContinueStatement: {
        return {
          ...EMPTY_STMT,
          fallthrough: null,
          continueLoop: stmt.label ? null : { call: null },
          labeledContinues: stmt.label
            ? new Map([[stmt.label.name, null]])
            : null,
        };
      }

      case AST_NODE_TYPES.IfStatement: {
        const test = analyzeExpr(stmt.test, scope);
        if (test.violation) {
          return violationResult(test.violation);
        }
        const cons = prependCallToStmt(
          test.call,
          analyzeStmt(stmt.consequent, scope),
        );
        if (cons.violation) {
          return cons;
        }
        const altRaw = stmt.alternate
          ? analyzeStmt(stmt.alternate, scope)
          : EMPTY_STMT;
        const alt = prependCallToStmt(test.call, altRaw);
        if (alt.violation) {
          return alt;
        }
        return {
          violation: null,
          fallthrough: mergeBranchPath(cons.fallthrough, alt.fallthrough),
          exit: mergeBranchPath(cons.exit, alt.exit),
          breakOut: mergeBranchPath(cons.breakOut, alt.breakOut),
          continueLoop: mergeBranchPath(cons.continueLoop, alt.continueLoop),
          labeledBreaks: mergeLabelMap(cons.labeledBreaks, alt.labeledBreaks),
          labeledContinues: mergeLabelMap(
            cons.labeledContinues,
            alt.labeledContinues,
          ),
        };
      }

      case AST_NODE_TYPES.SwitchStatement: {
        const disc = analyzeExpr(stmt.discriminant, scope);
        if (disc.violation) {
          return violationResult(disc.violation);
        }

        const switchScope = extendTrackedScopeWithBlock(
          scope,
          stmt.cases.flatMap((c) => c.consequent),
          trackedProps,
        );

        // JS evaluates discriminant followed by non-default case tests in source
        // order until one matches; default / no-match runs only after all tests.
        const caseEntryCalls: Array<CallHit | null> = [];
        let hasDefault = false;
        let runningTestCall = disc.call;
        for (const switchCase of stmt.cases) {
          if (switchCase.test === null) {
            hasDefault = true;
            caseEntryCalls.push(null);
            continue;
          }
          const testRes = analyzeExpr(switchCase.test, switchScope);
          if (testRes.violation) {
            return violationResult(testRes.violation);
          }
          const comb = combineCalls(runningTestCall, testRes.call);
          if (comb.violation) {
            return violationResult(comb.violation);
          }
          runningTestCall = comb.call;
          caseEntryCalls.push(runningTestCall);
        }
        const allTestsCall = runningTestCall;

        let carryFallthrough: PathState = null;
        let postSwitch: PathState = null;
        let exit: PathState = null;
        let continueLoop: PathState = null;
        let labeledBreaks: ReadonlyMap<string, CallHit | null> | null = null;
        let labeledContinues: ReadonlyMap<string, CallHit | null> | null = null;

        for (let i = 0; i < stmt.cases.length; i += 1) {
          const switchCase = stmt.cases[i]!;
          const freshEntryCall =
            switchCase.test === null ? allTestsCall : caseEntryCalls[i]!;
          const entryCall = carryFallthrough
            ? (carryFallthrough.call ?? freshEntryCall)
            : freshEntryCall;
          const caseRes = prependCallToStmt(
            entryCall,
            analyzeStmtList(switchCase.consequent, switchScope),
          );
          if (caseRes.violation) {
            return caseRes;
          }
          exit = mergeBranchPath(exit, caseRes.exit);
          continueLoop = mergeBranchPath(continueLoop, caseRes.continueLoop);
          labeledBreaks = mergeLabelMap(labeledBreaks, caseRes.labeledBreaks);
          labeledContinues = mergeLabelMap(
            labeledContinues,
            caseRes.labeledContinues,
          );
          postSwitch = mergeBranchPath(postSwitch, caseRes.breakOut);
          carryFallthrough = caseRes.fallthrough;
        }

        postSwitch = mergeBranchPath(postSwitch, carryFallthrough);
        if (!hasDefault) {
          postSwitch = mergeBranchPath(postSwitch, { call: allTestsCall });
        }

        return {
          violation: null,
          fallthrough: postSwitch,
          exit,
          breakOut: null,
          continueLoop,
          labeledBreaks,
          labeledContinues,
        };
      }

      case AST_NODE_TYPES.ForStatement:
      case AST_NODE_TYPES.ForInStatement:
      case AST_NODE_TYPES.ForOfStatement:
      case AST_NODE_TYPES.WhileStatement:
      case AST_NODE_TYPES.DoWhileStatement: {
        return analyzeLoopStmt(stmt, scope);
      }

      case AST_NODE_TYPES.TryStatement: {
        const tryRes = analyzeStmt(stmt.block, scope);
        if (tryRes.violation) {
          return tryRes;
        }
        let combined = tryRes;
        if (stmt.handler) {
          const catchScope = shadowTrackedScopeWithPattern(
            scope,
            stmt.handler.param,
          );
          const catchRes = analyzeStmt(stmt.handler.body, catchScope);
          if (catchRes.violation) {
            return catchRes;
          }
          const worstCatch = prependCallToStmt(firstAnyCall(tryRes), catchRes);
          if (worstCatch.violation) {
            return worstCatch;
          }
          combined = {
            violation: null,
            fallthrough: mergeBranchPath(
              tryRes.fallthrough,
              worstCatch.fallthrough,
            ),
            exit: mergeBranchPath(tryRes.exit, worstCatch.exit),
            breakOut: mergeBranchPath(tryRes.breakOut, worstCatch.breakOut),
            continueLoop: mergeBranchPath(
              tryRes.continueLoop,
              worstCatch.continueLoop,
            ),
            labeledBreaks: mergeLabelMap(
              tryRes.labeledBreaks,
              worstCatch.labeledBreaks,
            ),
            labeledContinues: mergeLabelMap(
              tryRes.labeledContinues,
              worstCatch.labeledContinues,
            ),
          };
        }
        if (stmt.finalizer) {
          const finRes = analyzeStmt(stmt.finalizer, scope);
          if (finRes.violation) {
            return finRes;
          }
          const checkedFin = prependCallToStmt(firstAnyCall(combined), finRes);
          if (checkedFin.violation) {
            return checkedFin;
          }
          const finFall = finRes.fallthrough;
          const carryThrough = (path: PathState): PathState => {
            return path && finFall ? { call: path.call ?? finFall.call } : null;
          };
          const carryLabelMap = (
            map: ReadonlyMap<string, CallHit | null> | null,
          ): ReadonlyMap<string, CallHit | null> | null => {
            if (!map || !finFall) {
              return null;
            }
            if (!finFall.call) {
              return map;
            }
            const next = new Map<string, CallHit | null>();
            for (const [label, call] of map) {
              next.set(label, call ?? finFall.call);
            }
            return next;
          };
          return {
            violation: null,
            fallthrough: carryThrough(combined.fallthrough),
            exit: mergeBranchPath(carryThrough(combined.exit), checkedFin.exit),
            breakOut: mergeBranchPath(
              carryThrough(combined.breakOut),
              checkedFin.breakOut,
            ),
            continueLoop: mergeBranchPath(
              carryThrough(combined.continueLoop),
              checkedFin.continueLoop,
            ),
            labeledBreaks: mergeLabelMap(
              carryLabelMap(combined.labeledBreaks),
              checkedFin.labeledBreaks,
            ),
            labeledContinues: mergeLabelMap(
              carryLabelMap(combined.labeledContinues),
              checkedFin.labeledContinues,
            ),
          };
        }
        return combined;
      }

      case AST_NODE_TYPES.LabeledStatement: {
        const labels = new Set<string>();
        let inner: TSESTree.Statement = stmt;
        while (inner.type === AST_NODE_TYPES.LabeledStatement) {
          labels.add(inner.label.name);
          inner = inner.body;
        }
        if (isLoopStatement(inner)) {
          return analyzeLoopStmt(inner, scope, labels);
        }
        const res = analyzeStmt(inner, scope);
        if (res.violation) {
          return res;
        }
        let fallthrough = res.fallthrough;
        let labeledBreaks = res.labeledBreaks;
        for (const label of labels) {
          if (labeledBreaks?.has(label)) {
            fallthrough = mergeBranchPath(fallthrough, {
              call: labeledBreaks.get(label) ?? null,
            });
            labeledBreaks = withoutLabel(labeledBreaks, label);
          }
        }
        return { ...res, fallthrough, labeledBreaks };
      }

      default: {
        return EMPTY_STMT;
      }
    }
  }

  if (fn.body.type === AST_NODE_TYPES.BlockStatement) {
    return analyzeStmtList(fn.body.body, initialScope).violation;
  }
  return analyzeExpr(fn.body, initialScope).violation;
}

export default createRule<[], MessageIds>({
  name: "no-multi-command-in-handler",
  meta: {
    type: "problem",
    docs: {
      description:
        "Disallow orchestrating multiple sequential ccstate command calls in a single view handler",
      recommended: true,
      requiresTypeChecking: false,
    },
    schema: [],
    messages: {
      multipleCommandsInHandler:
        "Handler invokes '{{second}}' after '{{first}}'. Represent a user action with a single semantic command instead of orchestrating multiple Store writes in the view. See docs/react.md#user-or-domain-event-use-a-semantic-command.",
      commandInLoop:
        "Handler invokes '{{name}}' inside a loop, dispatching multiple Store writes from the view. Pass the batch to a single semantic command instead. See docs/react.md#user-or-domain-event-use-a-semantic-command.",
    },
  },
  defaultOptions: [],
  create(context) {
    return {
      "Program:exit"(program: TSESTree.Program): void {
        if (!context.sourceCode.text.includes("ccstate-react")) {
          return;
        }

        const hooks = collectHookBindings(program);
        if (
          hooks.useSetIds.size === 0 &&
          hooks.useLoadableSetIds.size === 0 &&
          hooks.namespaces.size === 0
        ) {
          return;
        }

        const visitorKeys = context.sourceCode.visitorKeys;
        const isTsxFile = context.filename.endsWith(".tsx");

        // 1. Collect all component and hook functions in this file.
        const components: ComponentInfo[] = [];
        const componentNodes = new Set<FunctionNode>();

        function discoverComponents(node: TSESTree.Node): void {
          if (isFunctionNode(node)) {
            const { isTarget, name } = resolveComponentOrHookName(
              node,
              isTsxFile,
            );
            if (isTarget) {
              componentNodes.add(node);
              components.push(
                buildComponentInfo(node, name, hooks, isTsxFile, visitorKeys),
              );
            }
          }
          visitChildren(node, visitorKeys, discoverComponents);
        }

        discoverComponents(program);

        if (components.length === 0) {
          return;
        }

        // 2. Propagate tracked setters across same-file JSX prop forwarding.
        propagateSameFileProps(components);

        // 3. Analyze every nested callback/handler inside each component/hook.
        for (const comp of components) {
          if (comp.trackedIdents.size === 0 && comp.trackedProps.size === 0) {
            continue;
          }

          const rootScope: TrackedScope = {
            idents: comp.trackedIdents,
            propsObjects: comp.propsObjects,
          };

          function scanHandlers(
            node: TSESTree.Node,
            scope: TrackedScope,
          ): void {
            if (node !== comp.node && isFunctionNode(node)) {
              if (componentNodes.has(node)) {
                // Separate component; analyzed in its own iteration.
                return;
              }
              const fnNames = collectFunctionScopeNames(node, visitorKeys);
              const fnScope = shadowTrackedScope(scope, fnNames);

              const violation = analyzeHandlerBody(
                node,
                comp.trackedProps,
                fnScope,
                visitorKeys,
              );
              if (violation) {
                if (violation.kind === "loop") {
                  context.report({
                    node: violation.second.node,
                    messageId: "commandInLoop",
                    data: { name: violation.second.name },
                  });
                } else {
                  context.report({
                    node: violation.second.node,
                    messageId: "multipleCommandsInHandler",
                    data: {
                      first: violation.first.name,
                      second: violation.second.name,
                    },
                  });
                }
              }

              // Continue scanning deeper nested callbacks with exact lexical scope.
              scanHandlers(node.body, fnScope);
              return;
            }

            let nextScope = scope;
            if (
              node !== comp.node.body &&
              node.type === AST_NODE_TYPES.BlockStatement
            ) {
              nextScope = extendTrackedScopeWithBlock(
                scope,
                node.body,
                comp.trackedProps,
              );
            } else if (node.type === AST_NODE_TYPES.SwitchStatement) {
              nextScope = extendTrackedScopeWithBlock(
                scope,
                node.cases.flatMap((c) => c.consequent),
                comp.trackedProps,
              );
            } else if (node.type === AST_NODE_TYPES.CatchClause) {
              nextScope = shadowTrackedScopeWithPattern(scope, node.param);
            } else if (node.type === AST_NODE_TYPES.ForStatement) {
              nextScope = shadowTrackedScopeWithLoopDecl(scope, node.init);
            } else if (
              node.type === AST_NODE_TYPES.ForInStatement ||
              node.type === AST_NODE_TYPES.ForOfStatement
            ) {
              nextScope = shadowTrackedScopeWithLoopDecl(scope, node.left);
            }

            visitChildren(node, visitorKeys, (child) => {
              scanHandlers(child, nextScope);
            });
          }

          scanHandlers(comp.node.body, rootScope);
        }
      },
    };
  },
});
