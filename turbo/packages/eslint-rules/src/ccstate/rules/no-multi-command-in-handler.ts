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
 *   multi-hop destructured, `...rest`, `props.x`, and spread forwarding).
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

/**
 * Maps reachable control-flow completion channels to the tracked call (if any)
 * already executed on a path reaching that channel:
 * - `"fallthrough"`: normal completion
 * - `"exit"`: `return` / `throw`
 * - `"break"` / `"continue"`: unlabeled jumps
 * - `"break:<label>"` / `"continue:<label>"`: labeled jumps
 */
type Outcomes = ReadonlyMap<string, CallHit | null>;
type StmtResult =
  | { readonly violation: Violation; readonly outcomes: null }
  | { readonly violation: null; readonly outcomes: Outcomes };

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
  readonly localAliases: Array<{
    readonly alias: string;
    readonly source: PropSource;
  }>;
  readonly propToLocals: Map<string, Set<string>>;
  readonly propsObjects: Map<string, ReadonlySet<string>>;
  readonly propEdges: JsxPropEdge[];
  readonly spreadEdges: JsxSpreadEdge[];
  jsxEdgesScanned: boolean;
  readonly trackedIdents: Set<string>;
  readonly trackedProps: Set<string>;
}

interface ScopeScanContext {
  readonly visitorKeys: VisitorKeys;
  readonly hasVarKeyword: boolean;
  readonly fnScopeCache: Map<FunctionNode, ReadonlySet<string>>;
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

interface DestructuredProps {
  readonly propBindings: Array<{
    readonly propName: string;
    readonly localName: string;
  }>;
  readonly destructuredNames: Set<string>;
  readonly restName: string | null;
}

const FALLTHROUGH = "fallthrough";
const EXIT = "exit";
const BREAK = "break";
const CONTINUE = "continue";
const breakKey = (label: string): string => `break:${label}`;
const continueKey = (label: string): string => `continue:${label}`;

const CCSTATE_REACT_MODULES = new Set([
  "ccstate-react",
  "ccstate-react/experimental",
]);

const EMPTY_EXPR: ExprResult = { violation: null, call: null };
const EMPTY_OUTCOMES: Outcomes = new Map([[FALLTHROUGH, null]]);
const EMPTY_STMT: StmtResult = { violation: null, outcomes: EMPTY_OUTCOMES };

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
    isTypeWrapper(current) ||
    current.type === AST_NODE_TYPES.ChainExpression
  ) {
    current = (
      current as
        | TSESTree.TSAsExpression
        | TSESTree.TSSatisfiesExpression
        | TSESTree.TSNonNullExpression
        | TSESTree.TSTypeAssertion
        | TSESTree.ChainExpression
    ).expression;
  }
  return current;
}

function getStaticMemberProp(
  node: TSESTree.Expression,
): { readonly objectName: string; readonly propName: string } | null {
  if (
    node.type !== AST_NODE_TYPES.MemberExpression ||
    (node.computed && node.property.type !== AST_NODE_TYPES.Literal) ||
    node.object.type !== AST_NODE_TYPES.Identifier
  ) {
    return null;
  }
  const propName = getPropertyKeyName(node.property);
  return propName ? { objectName: node.object.name, propName } : null;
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
  const member = getStaticMemberProp(callee);
  return (
    member !== null &&
    member.objectName === "React" &&
    (member.propName === "memo" || member.propName === "forwardRef")
  );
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
      if (
        spec.type === AST_NODE_TYPES.ImportSpecifier &&
        spec.importKind !== "type"
      ) {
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
  const member = getStaticMemberProp(callee);
  if (
    member &&
    !shadowedHooks.has(member.objectName) &&
    hooks.namespaces.has(member.objectName) &&
    (member.propName === "useSet" || member.propName === "useLoadableSet")
  ) {
    return member.propName;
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
        extractPatternIdentifiers(
          prop.type === AST_NODE_TYPES.RestElement ? prop.argument : prop.value,
          out,
        );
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
    const valueNode =
      prop.value.type === AST_NODE_TYPES.AssignmentPattern
        ? prop.value.left
        : prop.value;
    if (valueNode.type === AST_NODE_TYPES.Identifier) {
      propBindings.push({ propName, localName: valueNode.name });
    }
  }

  return { propBindings, destructuredNames, restName };
}

const SKIP_VISITOR_KEYS = new Set([
  "typeAnnotation",
  "typeParameters",
  "typeArguments",
  "returnType",
  "superTypeArguments",
  "implements",
]);

const SKIP_NODE_TYPES = new Set<string>([
  AST_NODE_TYPES.TSInterfaceDeclaration,
  AST_NODE_TYPES.TSTypeAliasDeclaration,
  AST_NODE_TYPES.TSDeclareFunction,
  AST_NODE_TYPES.ImportDeclaration,
  AST_NODE_TYPES.ExportAllDeclaration,
]);

const RUNTIME_VISITOR_KEYS_CACHE = new WeakMap<VisitorKeys, VisitorKeys>();
const EMPTY_KEYS: readonly string[] = [];

function getRuntimeVisitorKeys(visitorKeys: VisitorKeys): VisitorKeys {
  const cached = RUNTIME_VISITOR_KEYS_CACHE.get(visitorKeys);
  if (cached) {
    return cached;
  }
  const filtered: Record<string, readonly string[]> = {};
  for (const [nodeType, keys] of Object.entries(visitorKeys)) {
    if (!keys || keys.length === 0 || SKIP_NODE_TYPES.has(nodeType)) {
      filtered[nodeType] = EMPTY_KEYS;
      continue;
    }
    const kept = keys.filter((key) => !SKIP_VISITOR_KEYS.has(key));
    filtered[nodeType] = kept.length === 0 ? EMPTY_KEYS : kept;
  }
  RUNTIME_VISITOR_KEYS_CACHE.set(visitorKeys, filtered);
  return filtered;
}

function visitChildren(
  node: TSESTree.Node,
  visitorKeys: VisitorKeys,
  visit: (child: TSESTree.Node) => void,
): void {
  const keys = visitorKeys[node.type];
  if (!keys || keys.length === 0) {
    return;
  }
  const record = node as unknown as Record<string, unknown>;
  for (let i = 0; i < keys.length; i += 1) {
    const value = record[keys[i]!];
    if (!value) {
      continue;
    }
    if (Array.isArray(value)) {
      for (let j = 0; j < value.length; j += 1) {
        const item: unknown = value[j];
        if (item && typeof item === "object" && "type" in item) {
          visit(item as TSESTree.Node);
        }
      }
    } else if (typeof value === "object" && "type" in value) {
      visit(value as TSESTree.Node);
    }
  }
}

function collectFunctionScopeNames(
  fn: FunctionNode,
  scanCtx: ScopeScanContext,
): ReadonlySet<string> {
  const cached = scanCtx.fnScopeCache.get(fn);
  if (cached) {
    return cached;
  }
  const names = new Set<string>();
  for (const param of fn.params) {
    extractPatternIdentifiers(param, names);
  }
  if (fn.type === AST_NODE_TYPES.FunctionExpression && fn.id) {
    names.add(fn.id.name);
  }
  if (scanCtx.hasVarKeyword) {
    const scanHoistedVars = (node: TSESTree.Node): void => {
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
      visitChildren(node, scanCtx.visitorKeys, scanHoistedVars);
    };
    scanHoistedVars(fn.body);
  }
  scanCtx.fnScopeCache.set(fn, names);
  return names;
}

function collectBlockDeclaredNames(
  stmts: readonly TSESTree.Statement[],
  includeVar = false,
): Set<string> {
  const names = new Set<string>();
  for (const stmt of stmts) {
    if (
      stmt.type === AST_NODE_TYPES.VariableDeclaration &&
      (includeVar || stmt.kind !== "var")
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

function collectNodeScopeShadowNames(node: TSESTree.Node): Set<string> | null {
  if (node.type === AST_NODE_TYPES.CatchClause && node.param) {
    const names = new Set<string>();
    extractPatternIdentifiers(node.param, names);
    return names;
  }
  const loopDecl =
    node.type === AST_NODE_TYPES.ForStatement
      ? node.init
      : node.type === AST_NODE_TYPES.ForInStatement ||
          node.type === AST_NODE_TYPES.ForOfStatement
        ? node.left
        : null;
  if (
    loopDecl?.type === AST_NODE_TYPES.VariableDeclaration &&
    loopDecl.kind !== "var"
  ) {
    const names = new Set<string>();
    for (const decl of loopDecl.declarations) {
      extractPatternIdentifiers(decl.id, names);
    }
    return names;
  }
  return null;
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
    return scope.shadowed.has(unwrapped.name)
      ? null
      : { kind: "ident", name: unwrapped.name };
  }
  const member = getStaticMemberProp(unwrapped);
  if (!member) {
    return null;
  }
  const excluded = scope.propsObjects.get(member.objectName);
  return excluded && !excluded.has(member.propName)
    ? { kind: "prop", propName: member.propName }
    : null;
}

function applyConstPropBindings(
  stmts: readonly TSESTree.Statement[],
  handlers: {
    readonly getExcluded: (name: string) => ReadonlySet<string> | undefined;
    readonly setPropsObject: (
      name: string,
      excluded: ReadonlySet<string>,
    ) => void;
    readonly onDestructuredProp: (propName: string, localName: string) => void;
    readonly onIdentifierAlias: (
      localName: string,
      init: TSESTree.Expression,
    ) => void;
  },
): void {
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
        const excluded = handlers.getExcluded(init.name);
        if (!excluded) {
          continue;
        }
        const parsed = parseObjectPatternProps(decl.id, excluded);
        for (const { propName, localName } of parsed.propBindings) {
          handlers.onDestructuredProp(propName, localName);
        }
        if (parsed.restName) {
          handlers.setPropsObject(parsed.restName, parsed.destructuredNames);
        }
      } else if (decl.id.type === AST_NODE_TYPES.Identifier) {
        if (init.type === AST_NODE_TYPES.Identifier) {
          const excluded = handlers.getExcluded(init.name);
          if (excluded) {
            handlers.setPropsObject(decl.id.name, excluded);
            continue;
          }
        }
        handlers.onIdentifierAlias(decl.id.name, init);
      }
    }
  }
}

function shadowRenderScope(
  base: RenderScope,
  names: ReadonlySet<string>,
): RenderScope {
  if (names.size === 0) {
    return base;
  }
  const shadowed = new Set(base.shadowed);
  let aliases: Map<string, PropSource> | null = null;
  let propsObjects: Map<string, ReadonlySet<string>> | null = null;
  for (const name of names) {
    shadowed.add(name);
    if (base.aliases.has(name)) {
      aliases ??= new Map(base.aliases);
      aliases.delete(name);
    }
    if (base.propsObjects.has(name)) {
      propsObjects ??= new Map(base.propsObjects);
      propsObjects.delete(name);
    }
  }
  return {
    shadowed,
    aliases: aliases ?? base.aliases,
    propsObjects: propsObjects ?? base.propsObjects,
  };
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
  const curScope: RenderScope = { shadowed, aliases, propsObjects };
  applyConstPropBindings(stmts, {
    getExcluded: (name) => propsObjects.get(name),
    setPropsObject: (name, excluded) => {
      propsObjects.set(name, excluded);
    },
    onDestructuredProp: (propName, localName) => {
      aliases.set(localName, { kind: "prop", propName });
    },
    onIdentifierAlias: (localName, init) => {
      const source = resolvePropSource(init, curScope);
      if (source) {
        aliases.set(localName, source);
      }
    },
  });
  return curScope;
}

function addPropLocal(
  propToLocals: Map<string, Set<string>>,
  propName: string,
  localName: string,
): void {
  let locals = propToLocals.get(propName);
  if (!locals) {
    locals = new Set();
    propToLocals.set(propName, locals);
  }
  locals.add(localName);
}

function buildComponentInfo(
  node: FunctionNode,
  name: string | null,
  hooks: HookBindings,
): ComponentInfo {
  const directSetters = new Set<string>();
  const localAliases: Array<{
    readonly alias: string;
    readonly source: PropSource;
  }> = [];
  const propToLocals = new Map<string, Set<string>>();
  const propsObjects = new Map<string, ReadonlySet<string>>();

  const shadowedHooks = new Set<string>();
  for (const param of node.params) {
    extractPatternIdentifiers(param, shadowedHooks);
  }

  const firstParam = node.params[0];
  if (firstParam) {
    const binding =
      firstParam.type === AST_NODE_TYPES.AssignmentPattern
        ? firstParam.left
        : firstParam;
    if (binding.type === AST_NODE_TYPES.ObjectPattern) {
      const parsed = parseObjectPatternProps(binding, new Set());
      for (const { propName, localName } of parsed.propBindings) {
        addPropLocal(propToLocals, propName, localName);
      }
      if (parsed.restName) {
        propsObjects.set(parsed.restName, parsed.destructuredNames);
      }
    } else if (binding.type === AST_NODE_TYPES.Identifier) {
      propsObjects.set(binding.name, new Set());
    }
  }

  const rootRenderScope: RenderScope = {
    shadowed: new Set(),
    aliases: new Map(),
    propsObjects,
  };

  if (node.body.type === AST_NODE_TYPES.BlockStatement) {
    for (const localName of collectBlockDeclaredNames(node.body.body, true)) {
      shadowedHooks.add(localName);
    }
    for (const stmt of node.body.body) {
      if (stmt.type !== AST_NODE_TYPES.VariableDeclaration) {
        continue;
      }
      for (const decl of stmt.declarations) {
        if (!decl.init) {
          continue;
        }
        const hookKind = classifyHookCall(decl.init, hooks, shadowedHooks);
        if (
          hookKind === "useSet" &&
          decl.id.type === AST_NODE_TYPES.Identifier
        ) {
          directSetters.add(decl.id.name);
        } else if (
          hookKind === "useLoadableSet" &&
          decl.id.type === AST_NODE_TYPES.ArrayPattern
        ) {
          const elem = decl.id.elements[1];
          const target =
            elem?.type === AST_NODE_TYPES.AssignmentPattern ? elem.left : elem;
          if (target?.type === AST_NODE_TYPES.Identifier) {
            directSetters.add(target.name);
          }
        }
      }
    }
    applyConstPropBindings(node.body.body, {
      getExcluded: (id) => propsObjects.get(id),
      setPropsObject: (id, excluded) => {
        propsObjects.set(id, excluded);
      },
      onDestructuredProp: (propName, localName) => {
        addPropLocal(propToLocals, propName, localName);
      },
      onIdentifierAlias: (localName, init) => {
        if (directSetters.has(localName)) {
          return;
        }
        const source = resolvePropSource(init, rootRenderScope);
        if (source) {
          localAliases.push({ alias: localName, source });
        }
      },
    });
  }

  return {
    name,
    node,
    localAliases,
    propToLocals,
    propsObjects,
    propEdges: [],
    spreadEdges: [],
    jsxEdgesScanned: false,
    trackedIdents: new Set(directSetters),
    trackedProps: new Set<string>(),
  };
}

function ensureComponentJsxEdges(
  comp: ComponentInfo,
  componentNodes: ReadonlySet<FunctionNode>,
  scanCtx: ScopeScanContext,
): void {
  if (comp.jsxEdgesScanned) {
    return;
  }
  comp.jsxEdgesScanned = true;
  const { node, propEdges, spreadEdges } = comp;
  const rootRenderScope: RenderScope = {
    shadowed: new Set(),
    aliases: new Map(),
    propsObjects: comp.propsObjects,
  };

  function scanJsxEdges(current: TSESTree.Node, scope: RenderScope): void {
    if (current !== node && isFunctionNode(current)) {
      if (componentNodes.has(current)) {
        return;
      }
      scanJsxEdges(
        current.body,
        shadowRenderScope(scope, collectFunctionScopeNames(current, scanCtx)),
      );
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
    } else {
      const shadowed = collectNodeScopeShadowNames(current);
      if (shadowed) {
        nextScope = shadowRenderScope(scope, shadowed);
      }
    }

    if (
      current.type === AST_NODE_TYPES.JSXOpeningElement &&
      current.name.type === AST_NODE_TYPES.JSXIdentifier &&
      /^[A-Z]/u.test(current.name.name)
    ) {
      const targetName = current.name.name;
      // Walk right-to-left so explicit JSX attributes override earlier spreads
      // and duplicate attributes (e.g. `<Leaf {...props} onSave={local} />`).
      const overridden = new Set<string>();
      for (let i = current.attributes.length - 1; i >= 0; i -= 1) {
        const attr = current.attributes[i]!;
        if (
          attr.type === AST_NODE_TYPES.JSXAttribute &&
          attr.name.type === AST_NODE_TYPES.JSXIdentifier
        ) {
          const targetProp = attr.name.name;
          if (overridden.has(targetProp)) {
            continue;
          }
          overridden.add(targetProp);
          if (
            attr.value?.type === AST_NODE_TYPES.JSXExpressionContainer &&
            attr.value.expression.type !== AST_NODE_TYPES.JSXEmptyExpression
          ) {
            const source = resolvePropSource(attr.value.expression, nextScope);
            if (source) {
              propEdges.push({ targetName, targetProp, source });
            }
          }
        } else if (attr.type === AST_NODE_TYPES.JSXSpreadAttribute) {
          const arg = unwrapExpression(attr.argument);
          const excludedProps =
            arg.type === AST_NODE_TYPES.Identifier
              ? nextScope.propsObjects.get(arg.name)
              : undefined;
          if (excludedProps) {
            const effectiveExcluded =
              overridden.size > 0
                ? new Set([...excludedProps, ...overridden])
                : excludedProps;
            spreadEdges.push({ targetName, excludedProps: effectiveExcluded });
          }
        }
      }
    }

    visitChildren(current, scanCtx.visitorKeys, (child) => {
      scanJsxEdges(child, nextScope);
    });
  }

  scanJsxEdges(node.body, rootRenderScope);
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

function propagateSameFileProps(
  components: readonly ComponentInfo[],
  componentNodes: ReadonlySet<FunctionNode>,
  scanCtx: ScopeScanContext,
): void {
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
      if (comp.trackedIdents.size === 0 && comp.trackedProps.size === 0) {
        continue;
      }
      ensureComponentJsxEdges(comp, componentNodes, scanCtx);
      for (const edge of comp.propEdges) {
        const isTracked =
          edge.source.kind === "ident"
            ? comp.trackedIdents.has(edge.source.name)
            : comp.trackedProps.has(edge.source.propName);
        const targets = isTracked ? byName.get(edge.targetName) : undefined;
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
        const targets =
          comp.trackedProps.size > 0
            ? byName.get(spread.targetName)
            : undefined;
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
  return idents || propsObjects
    ? {
        idents: idents ?? scope.idents,
        propsObjects: propsObjects ?? scope.propsObjects,
      }
    : scope;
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
  const curIdents = (): ReadonlySet<string> => idents ?? afterShadow.idents;
  const curProps = (): ReadonlyMap<string, ReadonlySet<string>> =>
    propsObjects ?? afterShadow.propsObjects;

  applyConstPropBindings(stmts, {
    getExcluded: (name) => curProps().get(name),
    setPropsObject: (name, excluded) => {
      propsObjects ??= new Map(afterShadow.propsObjects);
      propsObjects.set(name, excluded);
    },
    onDestructuredProp: (propName, localName) => {
      if (trackedProps.has(propName)) {
        idents ??= new Set(afterShadow.idents);
        idents.add(localName);
      }
    },
    onIdentifierAlias: (localName, init) => {
      if (init.type === AST_NODE_TYPES.Identifier) {
        if (curIdents().has(init.name)) {
          idents ??= new Set(afterShadow.idents);
          idents.add(localName);
        }
        return;
      }
      const member = getStaticMemberProp(init);
      if (!member) {
        return;
      }
      const excluded = curProps().get(member.objectName);
      if (
        excluded &&
        !excluded.has(member.propName) &&
        trackedProps.has(member.propName)
      ) {
        idents ??= new Set(afterShadow.idents);
        idents.add(localName);
      }
    },
  });

  return idents || propsObjects
    ? {
        idents: idents ?? afterShadow.idents,
        propsObjects: propsObjects ?? afterShadow.propsObjects,
      }
    : afterShadow;
}

function violationResult(violation: Violation): StmtResult {
  return { violation, outcomes: null };
}

function combineCalls(
  first: CallHit | null,
  second: CallHit | null,
): { readonly violation: Violation | null; readonly call: CallHit | null } {
  if (first && second) {
    return { violation: { kind: "sequence", first, second }, call: first };
  }
  return { violation: null, call: first ?? second };
}

function mergeOutcomeKey(
  target: Map<string, CallHit | null>,
  key: string,
  call: CallHit | null,
): void {
  const existing = target.get(key) ?? null;
  target.set(key, existing ?? call);
}

function mergeOutcomes(a: Outcomes, b: Outcomes): Outcomes {
  if (a.size === 0) {
    return b;
  }
  if (b.size === 0) {
    return a;
  }
  const merged = new Map(a);
  for (const [key, call] of b) {
    mergeOutcomeKey(merged, key, call);
  }
  return merged;
}

function prependCall(prefix: CallHit | null, stmt: StmtResult): StmtResult {
  if (stmt.violation || !prefix || stmt.outcomes.size === 0) {
    return stmt;
  }
  const next = new Map<string, CallHit | null>();
  for (const [key, call] of stmt.outcomes) {
    if (call) {
      return violationResult({ kind: "sequence", first: prefix, second: call });
    }
    next.set(key, prefix);
  }
  return { violation: null, outcomes: next };
}

function firstAnyCall(outcomes: Outcomes): CallHit | null {
  for (const call of outcomes.values()) {
    if (call) {
      return call;
    }
  }
  return null;
}

function singleOutcome(key: string, call: CallHit | null): StmtResult {
  if (key === FALLTHROUGH && call === null) {
    return EMPTY_STMT;
  }
  return { violation: null, outcomes: new Map([[key, call]]) };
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
      return scope.idents.has(callee.name) ? { node, name: callee.name } : null;
    }
    const member = getStaticMemberProp(callee);
    if (!member) {
      return null;
    }
    const excluded = scope.propsObjects.get(member.objectName);
    if (
      excluded &&
      !excluded.has(member.propName) &&
      trackedProps.has(member.propName)
    ) {
      return { node, name: `${member.objectName}.${member.propName}` };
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
    if (node.type === AST_NODE_TYPES.ConditionalExpression) {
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
      const left = combineCalls(test.call, cons.call);
      if (left.violation) {
        return left;
      }
      const right = combineCalls(test.call, alt.call);
      if (right.violation) {
        return right;
      }
      return { violation: null, call: left.call ?? right.call };
    }

    let cur: CallHit | null = null;
    let foundViolation: Violation | null = null;
    if (node.type === AST_NODE_TYPES.CallExpression) {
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
        const comb = combineCalls(cur, argRes.call);
        if (comb.violation) {
          return comb;
        }
        cur = comb.call;
      }
      const selfHit = matchTrackedCall(node, scope);
      return selfHit
        ? combineCalls(cur, selfHit)
        : { violation: null, call: cur };
    }

    visitChildren(node, visitorKeys, (child) => {
      if (foundViolation) {
        return;
      }
      const childRes = analyzeExpr(child, scope);
      if (childRes.violation) {
        foundViolation = childRes.violation;
        return;
      }
      const comb = combineCalls(cur, childRes.call);
      if (comb.violation) {
        foundViolation = comb.violation;
        return;
      }
      cur = comb.call;
    });
    return { violation: foundViolation, call: cur };
  }

  function analyzeStmtList(
    stmts: readonly TSESTree.Statement[],
    scope: TrackedScope,
    extendScope = true,
  ): StmtResult {
    const blockScope = extendScope
      ? extendTrackedScopeWithBlock(scope, stmts, trackedProps)
      : scope;
    let curCall: CallHit | null = null;
    let reachable = true;
    const abrupt = new Map<string, CallHit | null>();

    for (const stmt of stmts) {
      if (!reachable) {
        break;
      }
      const res = prependCall(curCall, analyzeStmt(stmt, blockScope));
      if (res.violation) {
        return res;
      }
      for (const [key, call] of res.outcomes) {
        if (key !== FALLTHROUGH) {
          mergeOutcomeKey(abrupt, key, call);
        }
      }
      if (res.outcomes.has(FALLTHROUGH)) {
        curCall = res.outcomes.get(FALLTHROUGH) ?? null;
      } else {
        reachable = false;
      }
    }

    if (abrupt.size === 0) {
      return reachable
        ? singleOutcome(FALLTHROUGH, curCall)
        : { violation: null, outcomes: abrupt };
    }
    if (reachable) {
      abrupt.set(FALLTHROUGH, curCall);
    }
    return { violation: null, outcomes: abrupt };
  }

  function analyzeLoop(args: {
    readonly initExpr?: TSESTree.Node | null;
    readonly testExpr?: TSESTree.Expression | null;
    readonly iterPrefixExpr?: TSESTree.Node | null;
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

    const prefixRes = analyzeExpr(args.iterPrefixExpr, scope);
    if (prefixRes.violation) {
      return violationResult(prefixRes.violation);
    }
    const bodyRes = prependCall(prefixRes.call, analyzeStmt(args.body, scope));
    if (bodyRes.violation) {
      return bodyRes;
    }

    const updateRes = analyzeExpr(args.updateExpr, scope);
    if (updateRes.violation) {
      return violationResult(updateRes.violation);
    }

    const breakKeys = new Set([BREAK]);
    const continueKeys = new Set([CONTINUE]);
    if (labels) {
      for (const label of labels) {
        breakKeys.add(breakKey(label));
        continueKeys.add(continueKey(label));
      }
    }

    let canContinue = bodyRes.outcomes.has(FALLTHROUGH);
    let iterCall = bodyRes.outcomes.get(FALLTHROUGH) ?? null;
    let canBreak = false;
    let breakCall: CallHit | null = null;
    const outerAbrupt = new Map<string, CallHit | null>();

    for (const [key, call] of bodyRes.outcomes) {
      if (key === FALLTHROUGH) {
        continue;
      }
      if (continueKeys.has(key)) {
        canContinue = true;
        iterCall ??= call;
      } else if (breakKeys.has(key)) {
        canBreak = true;
        breakCall ??= call;
      } else {
        outerAbrupt.set(key, call);
      }
    }

    if (canContinue) {
      const testAndBody = args.postTest
        ? combineCalls(iterCall, testRes.call)
        : combineCalls(testRes.call, iterCall);
      if (testAndBody.violation) {
        return violationResult(testAndBody.violation);
      }
      const cycle = combineCalls(testAndBody.call, updateRes.call);
      if (cycle.violation) {
        return violationResult(cycle.violation);
      }
      if (cycle.call) {
        return violationResult({
          kind: "loop",
          first: cycle.call,
          second: cycle.call,
        });
      }
    }

    const entryCall = entryRes.call;
    const postOutcomes = new Map<string, CallHit | null>();
    if (!args.postTest || canContinue) {
      postOutcomes.set(FALLTHROUGH, entryCall);
    }
    if (canBreak) {
      const comb = combineCalls(entryCall, breakCall);
      if (comb.violation) {
        return violationResult(comb.violation);
      }
      mergeOutcomeKey(postOutcomes, FALLTHROUGH, comb.call);
    }
    for (const [key, call] of outerAbrupt) {
      const comb = combineCalls(entryCall, call);
      if (comb.violation) {
        return violationResult(comb.violation);
      }
      postOutcomes.set(key, comb.call);
    }
    return { violation: null, outcomes: postOutcomes };
  }

  function analyzeLoopStmt(
    stmt: TSESTree.Statement,
    scope: TrackedScope,
    labels?: ReadonlySet<string>,
  ): StmtResult {
    const shadowed = collectNodeScopeShadowNames(stmt);
    const loopScope = shadowed ? shadowTrackedScope(scope, shadowed) : scope;
    switch (stmt.type) {
      case AST_NODE_TYPES.ForStatement: {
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
        return analyzeLoop({
          initExpr: stmt.right,
          iterPrefixExpr: stmt.left,
          body: stmt.body,
          scope: loopScope,
          labels,
        });
      }
      case AST_NODE_TYPES.WhileStatement: {
        return analyzeLoop({
          testExpr: stmt.test,
          body: stmt.body,
          scope: loopScope,
          labels,
        });
      }
      case AST_NODE_TYPES.DoWhileStatement: {
        return analyzeLoop({
          testExpr: stmt.test,
          postTest: true,
          body: stmt.body,
          scope: loopScope,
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
      case AST_NODE_TYPES.ExpressionStatement: {
        const res = analyzeExpr(stmt.expression, scope);
        return res.violation
          ? violationResult(res.violation)
          : singleOutcome(FALLTHROUGH, res.call);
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
        return singleOutcome(FALLTHROUGH, cur);
      }
      case AST_NODE_TYPES.ReturnStatement:
      case AST_NODE_TYPES.ThrowStatement: {
        const res = analyzeExpr(stmt.argument, scope);
        return res.violation
          ? violationResult(res.violation)
          : singleOutcome(EXIT, res.call);
      }
      case AST_NODE_TYPES.BreakStatement: {
        return singleOutcome(
          stmt.label ? breakKey(stmt.label.name) : BREAK,
          null,
        );
      }
      case AST_NODE_TYPES.ContinueStatement: {
        return singleOutcome(
          stmt.label ? continueKey(stmt.label.name) : CONTINUE,
          null,
        );
      }
      case AST_NODE_TYPES.IfStatement: {
        const test = analyzeExpr(stmt.test, scope);
        if (test.violation) {
          return violationResult(test.violation);
        }
        const cons = prependCall(
          test.call,
          analyzeStmt(stmt.consequent, scope),
        );
        if (cons.violation) {
          return cons;
        }
        const alt = prependCall(
          test.call,
          stmt.alternate ? analyzeStmt(stmt.alternate, scope) : EMPTY_STMT,
        );
        if (alt.violation) {
          return alt;
        }
        return {
          violation: null,
          outcomes: mergeOutcomes(cons.outcomes, alt.outcomes),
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

        const caseTestCalls: Array<CallHit | null> = [];
        let hasDefault = false;
        let runningTestCall = disc.call;
        for (const switchCase of stmt.cases) {
          if (switchCase.test === null) {
            hasDefault = true;
            caseTestCalls.push(null);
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
          caseTestCalls.push(runningTestCall);
        }
        const allTestsCall = runningTestCall;

        let carryFallthrough: { readonly call: CallHit | null } | null = null;
        const out = new Map<string, CallHit | null>();
        for (let i = 0; i < stmt.cases.length; i += 1) {
          const switchCase = stmt.cases[i]!;
          const freshEntry =
            switchCase.test === null ? allTestsCall : caseTestCalls[i]!;
          const entryCall = carryFallthrough
            ? (carryFallthrough.call ?? freshEntry)
            : freshEntry;
          const caseRes = prependCall(
            entryCall,
            analyzeStmtList(switchCase.consequent, switchScope, false),
          );
          if (caseRes.violation) {
            return caseRes;
          }
          for (const [key, call] of caseRes.outcomes) {
            if (key === FALLTHROUGH) {
              continue;
            }
            mergeOutcomeKey(out, key === BREAK ? FALLTHROUGH : key, call);
          }
          carryFallthrough = caseRes.outcomes.has(FALLTHROUGH)
            ? { call: caseRes.outcomes.get(FALLTHROUGH) ?? null }
            : null;
        }
        if (carryFallthrough) {
          mergeOutcomeKey(out, FALLTHROUGH, carryFallthrough.call);
        }
        if (!hasDefault) {
          mergeOutcomeKey(out, FALLTHROUGH, allTestsCall);
        }
        return { violation: null, outcomes: out };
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
        let combined = tryRes.outcomes;
        if (stmt.handler) {
          const catchShadow = collectNodeScopeShadowNames(stmt.handler);
          const catchScope = catchShadow
            ? shadowTrackedScope(scope, catchShadow)
            : scope;
          const catchRes = prependCall(
            firstAnyCall(tryRes.outcomes),
            analyzeStmt(stmt.handler.body, catchScope),
          );
          if (catchRes.violation) {
            return catchRes;
          }
          combined = mergeOutcomes(combined, catchRes.outcomes);
        }
        if (stmt.finalizer) {
          const finRes = analyzeStmt(stmt.finalizer, scope);
          if (finRes.violation) {
            return finRes;
          }
          const checkedFin = prependCall(firstAnyCall(combined), finRes);
          if (checkedFin.violation) {
            return checkedFin;
          }
          const out = new Map<string, CallHit | null>();
          if (finRes.outcomes.has(FALLTHROUGH)) {
            const finCall = finRes.outcomes.get(FALLTHROUGH) ?? null;
            for (const [key, call] of combined) {
              out.set(key, call ?? finCall);
            }
          }
          for (const [key, call] of checkedFin.outcomes) {
            if (key !== FALLTHROUGH) {
              mergeOutcomeKey(out, key, call);
            }
          }
          return { violation: null, outcomes: out };
        }
        return { violation: null, outcomes: combined };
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
        const out = new Map(res.outcomes);
        for (const label of labels) {
          const key = breakKey(label);
          if (out.has(key)) {
            mergeOutcomeKey(out, FALLTHROUGH, out.get(key) ?? null);
            out.delete(key);
          }
        }
        return { violation: null, outcomes: out };
      }
      default: {
        return EMPTY_STMT;
      }
    }
  }

  return fn.body.type === AST_NODE_TYPES.BlockStatement
    ? analyzeStmtList(fn.body.body, initialScope).violation
    : analyzeExpr(fn.body, initialScope).violation;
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
    const sourceText = context.sourceCode.text;
    if (!sourceText.includes("ccstate-react")) {
      return {};
    }

    return {
      "Program:exit"(program: TSESTree.Program): void {
        const hooks = collectHookBindings(program);
        if (
          hooks.useSetIds.size === 0 &&
          hooks.useLoadableSetIds.size === 0 &&
          hooks.namespaces.size === 0
        ) {
          return;
        }

        const visitorKeys = getRuntimeVisitorKeys(
          context.sourceCode.visitorKeys,
        );
        const scanCtx: ScopeScanContext = {
          visitorKeys,
          hasVarKeyword: /\bvar\b/u.test(sourceText),
          fnScopeCache: new Map(),
        };
        const isTsxFile = context.filename.endsWith(".tsx");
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
              components.push(buildComponentInfo(node, name, hooks));
            }
          }
          visitChildren(node, visitorKeys, discoverComponents);
        }

        discoverComponents(program);
        if (components.length === 0) {
          return;
        }

        propagateSameFileProps(components, componentNodes, scanCtx);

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
                return;
              }
              const fnScope = shadowTrackedScope(
                scope,
                collectFunctionScopeNames(node, scanCtx),
              );
              const violation = analyzeHandlerBody(
                node,
                comp.trackedProps,
                fnScope,
                visitorKeys,
              );
              if (violation) {
                context.report(
                  violation.kind === "loop"
                    ? {
                        node: violation.second.node,
                        messageId: "commandInLoop",
                        data: { name: violation.second.name },
                      }
                    : {
                        node: violation.second.node,
                        messageId: "multipleCommandsInHandler",
                        data: {
                          first: violation.first.name,
                          second: violation.second.name,
                        },
                      },
                );
              }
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
            } else {
              const shadowed = collectNodeScopeShadowNames(node);
              if (shadowed) {
                nextScope = shadowTrackedScope(scope, shadowed);
              }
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
