/**
 * ESLint rule: no-multi-command-in-handler
 *
 * Enforces docs/react.md ("User or domain event: use a semantic command"):
 * a view event handler should forward the user action to a single semantic
 * ccstate command rather than orchestrating multiple sequential Store writes.
 *
 * Pure single-file AST analysis (no TypeScript type-checker):
 * - Tracks setters returned by `useSet` and `useLoadableSet` from
 *   `ccstate-react` / `ccstate-react/experimental` (including import aliases).
 * - Propagates tracked setters across same-file JSX prop forwarding (including
 *   multi-hop destructured and `props.x` forwarding).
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
  /** Non-null if any path exits the innermost switch/loop via unlabelled `break`. */
  readonly breakOut: PathState;
  /** Non-null if any path jumps to the next iteration via unlabelled `continue`. */
  readonly continueLoop: PathState;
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
  /** Local alias pairs inside render body: `const alias = source`. */
  readonly localAliases: Array<{
    readonly alias: string;
    readonly source: PropSource;
  }>;
  /** Destructured prop bindings: propName -> local identifier names. */
  readonly propToLocals: Map<string, Set<string>>;
  /** Destructured prop names excluded from `...rest` forwarding. */
  readonly destructuredPropNames: Set<string>;
  /** Direct `props` identifier param name (when param 0 is an Identifier). */
  readonly propsParamName: string | null;
  /** Rest object identifier name (when param 0 is `{ ...rest }`). */
  readonly restParamName: string | null;
  readonly propEdges: JsxPropEdge[];
  readonly spreadEdges: JsxSpreadEdge[];
  readonly trackedIdents: Set<string>;
  readonly trackedProps: Set<string>;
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

function getPropertyKeyName(node: TSESTree.Node): string | null {
  if (node.type === AST_NODE_TYPES.Identifier) {
    return node.name;
  }
  if (node.type === AST_NODE_TYPES.Literal && typeof node.value === "string") {
    return node.value;
  }
  return null;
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

function isReactWrapperCall(node: TSESTree.Node): boolean {
  if (node.type !== AST_NODE_TYPES.CallExpression) {
    return false;
  }
  const { callee } = node;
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

  let current: TSESTree.Node | undefined = node.parent;
  while (current && isReactWrapperCall(current)) {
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
  const foreignIds = new Set<string>();
  const localShadowed = new Set<string>();

  for (const stmt of program.body) {
    if (stmt.type === AST_NODE_TYPES.ImportDeclaration) {
      if (stmt.importKind === "type") {
        continue;
      }
      const isCcstateReact = CCSTATE_REACT_MODULES.has(stmt.source.value);
      for (const spec of stmt.specifiers) {
        if (spec.type === AST_NODE_TYPES.ImportSpecifier) {
          if (spec.importKind === "type") {
            continue;
          }
          const imported = getPropertyKeyName(spec.imported);
          if (isCcstateReact) {
            if (imported === "useSet") {
              useSetIds.add(spec.local.name);
            } else if (imported === "useLoadableSet") {
              useLoadableSetIds.add(spec.local.name);
            }
          } else {
            foreignIds.add(spec.local.name);
          }
        } else if (spec.type === AST_NODE_TYPES.ImportNamespaceSpecifier) {
          if (isCcstateReact) {
            namespaces.add(spec.local.name);
          } else {
            foreignIds.add(spec.local.name);
          }
        } else if (
          spec.type === AST_NODE_TYPES.ImportDefaultSpecifier &&
          !isCcstateReact
        ) {
          foreignIds.add(spec.local.name);
        }
      }
      continue;
    }

    if (stmt.type === AST_NODE_TYPES.FunctionDeclaration && stmt.id) {
      localShadowed.add(stmt.id.name);
    } else if (stmt.type === AST_NODE_TYPES.VariableDeclaration) {
      for (const decl of stmt.declarations) {
        if (decl.id.type === AST_NODE_TYPES.Identifier) {
          localShadowed.add(decl.id.name);
        }
      }
    }
  }

  if (!foreignIds.has("useSet") && !localShadowed.has("useSet")) {
    useSetIds.add("useSet");
  }
  if (
    !foreignIds.has("useLoadableSet") &&
    !localShadowed.has("useLoadableSet")
  ) {
    useLoadableSetIds.add("useLoadableSet");
  }

  return { useSetIds, useLoadableSetIds, namespaces };
}

function classifyHookCall(
  expr: TSESTree.Expression,
  hooks: HookBindings,
): "useSet" | "useLoadableSet" | null {
  const unwrapped = unwrapExpression(expr);
  if (unwrapped.type !== AST_NODE_TYPES.CallExpression) {
    return null;
  }
  const { callee } = unwrapped;
  if (callee.type === AST_NODE_TYPES.Identifier) {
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

function recordObjectPatternProps(
  pattern: TSESTree.ObjectPattern,
  propToLocals: Map<string, Set<string>>,
  destructuredPropNames: Set<string>,
): string | null {
  let restParamName: string | null = null;
  for (const prop of pattern.properties) {
    if (prop.type === AST_NODE_TYPES.RestElement) {
      if (prop.argument.type === AST_NODE_TYPES.Identifier) {
        restParamName = prop.argument.name;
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
    destructuredPropNames.add(propName);
    let valueNode: TSESTree.Node = prop.value;
    if (valueNode.type === AST_NODE_TYPES.AssignmentPattern) {
      valueNode = valueNode.left;
    }
    if (valueNode.type === AST_NODE_TYPES.Identifier) {
      let locals = propToLocals.get(propName);
      if (!locals) {
        locals = new Set();
        propToLocals.set(propName, locals);
      }
      locals.add(valueNode.name);
    }
  }
  return restParamName;
}

function visitChildren(
  node: TSESTree.Node,
  visitorKeys: Readonly<Record<string, readonly string[] | undefined>>,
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
  propsParamName: string | null,
  restParamName: string | null,
): PropSource | null {
  const unwrapped = unwrapExpression(expr);
  if (unwrapped.type === AST_NODE_TYPES.Identifier) {
    return { kind: "ident", name: unwrapped.name };
  }
  if (
    unwrapped.type === AST_NODE_TYPES.MemberExpression &&
    (!unwrapped.computed ||
      unwrapped.property.type === AST_NODE_TYPES.Literal) &&
    unwrapped.object.type === AST_NODE_TYPES.Identifier &&
    (unwrapped.object.name === propsParamName ||
      unwrapped.object.name === restParamName)
  ) {
    const propName = getPropertyKeyName(unwrapped.property);
    if (propName) {
      return { kind: "prop", propName };
    }
  }
  return null;
}

function buildComponentInfo(
  node: FunctionNode,
  name: string | null,
  hooks: HookBindings,
  isTsxFile: boolean,
  visitorKeys: Readonly<Record<string, readonly string[] | undefined>>,
): ComponentInfo {
  const directSetters = new Set<string>();
  const localAliases: Array<{
    readonly alias: string;
    readonly source: PropSource;
  }> = [];
  const propToLocals = new Map<string, Set<string>>();
  const destructuredPropNames = new Set<string>();
  let propsParamName: string | null = null;
  let restParamName: string | null = null;

  const firstParam = node.params[0];
  if (firstParam) {
    const binding = unwrapPattern(firstParam);
    if (binding?.type === AST_NODE_TYPES.ObjectPattern) {
      restParamName = recordObjectPatternProps(
        binding,
        propToLocals,
        destructuredPropNames,
      );
    } else if (binding?.type === AST_NODE_TYPES.Identifier) {
      propsParamName = binding.name;
    }
  }

  const propEdges: JsxPropEdge[] = [];
  const spreadEdges: JsxSpreadEdge[] = [];

  // Walk the component render body to collect direct hook bindings, aliases,
  // local destructuring of `props`, and same-file JSX prop edges.
  function scanRenderNode(
    current: TSESTree.Node,
    insideNestedFunction: boolean,
  ): void {
    if (current !== node && isFunctionNode(current)) {
      // A nested component/hook owns its own hook bindings and JSX edges.
      if (resolveComponentOrHookName(current, isTsxFile).isTarget) {
        return;
      }
      // Do not collect hook bindings from nested callbacks, but still scan
      // JSX returned inside `.map(...)` callbacks for same-file prop forwarding.
      scanRenderNode(current.body, true);
      return;
    }

    if (
      !insideNestedFunction &&
      current.type === AST_NODE_TYPES.VariableDeclarator &&
      current.init
    ) {
      const hookKind = classifyHookCall(current.init, hooks);
      if (
        hookKind === "useSet" &&
        current.id.type === AST_NODE_TYPES.Identifier
      ) {
        directSetters.add(current.id.name);
      } else if (
        hookKind === "useLoadableSet" &&
        current.id.type === AST_NODE_TYPES.ArrayPattern
      ) {
        const setterElem = current.id.elements[1];
        if (setterElem?.type === AST_NODE_TYPES.Identifier) {
          directSetters.add(setterElem.name);
        } else if (
          setterElem?.type === AST_NODE_TYPES.AssignmentPattern &&
          setterElem.left.type === AST_NODE_TYPES.Identifier
        ) {
          directSetters.add(setterElem.left.name);
        }
      } else if (
        current.id.type === AST_NODE_TYPES.ObjectPattern &&
        propsParamName !== null
      ) {
        const init = unwrapExpression(current.init);
        if (
          init.type === AST_NODE_TYPES.Identifier &&
          init.name === propsParamName
        ) {
          const rest = recordObjectPatternProps(
            current.id,
            propToLocals,
            destructuredPropNames,
          );
          if (rest && restParamName === null) {
            restParamName = rest;
          }
        }
      } else if (current.id.type === AST_NODE_TYPES.Identifier) {
        const source = resolvePropSource(
          current.init,
          propsParamName,
          restParamName,
        );
        if (source) {
          localAliases.push({ alias: current.id.name, source });
        }
      }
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
          const source = resolvePropSource(
            attr.value.expression,
            propsParamName,
            restParamName,
          );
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
            if (arg.name === propsParamName) {
              spreadEdges.push({ targetName, excludedProps: new Set() });
            } else if (arg.name === restParamName) {
              spreadEdges.push({
                targetName,
                excludedProps: destructuredPropNames,
              });
            }
          }
        }
      }
    }

    visitChildren(current, visitorKeys, (child) => {
      scanRenderNode(child, insideNestedFunction);
    });
  }

  scanRenderNode(node.body, false);

  const trackedIdents = new Set(directSetters);
  const trackedProps = new Set<string>();
  return {
    name,
    node,
    directSetters,
    localAliases,
    propToLocals,
    destructuredPropNames,
    propsParamName,
    restParamName,
    propEdges,
    spreadEdges,
    trackedIdents,
    trackedProps,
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

function collectFunctionScopeNames(
  fn: FunctionNode,
  visitorKeys: Readonly<Record<string, readonly string[] | undefined>>,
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

function extendShadowedWithBlock(
  base: ReadonlySet<string>,
  stmts: readonly TSESTree.Statement[],
): ReadonlySet<string> {
  let extended: Set<string> | null = null;
  for (const stmt of stmts) {
    if (
      stmt.type === AST_NODE_TYPES.VariableDeclaration &&
      stmt.kind !== "var"
    ) {
      extended ??= new Set(base);
      for (const decl of stmt.declarations) {
        extractPatternIdentifiers(decl.id, extended);
      }
    } else if (
      (stmt.type === AST_NODE_TYPES.FunctionDeclaration ||
        stmt.type === AST_NODE_TYPES.ClassDeclaration) &&
      stmt.id
    ) {
      extended ??= new Set(base);
      extended.add(stmt.id.name);
    }
  }
  return extended ?? base;
}

function extendShadowedWithPattern(
  base: ReadonlySet<string>,
  pattern: TSESTree.Node | null | undefined,
): ReadonlySet<string> {
  if (!pattern) {
    return base;
  }
  const extended = new Set(base);
  extractPatternIdentifiers(pattern, extended);
  return extended;
}

function extendShadowedWithLoopDecl(
  base: ReadonlySet<string>,
  decl: TSESTree.Node | null | undefined,
): ReadonlySet<string> {
  if (
    decl?.type === AST_NODE_TYPES.VariableDeclaration &&
    decl.kind !== "var"
  ) {
    const extended = new Set(base);
    for (const d of decl.declarations) {
      extractPatternIdentifiers(d.id, extended);
    }
    return extended;
  }
  return base;
}

const EMPTY_EXPR: ExprResult = { violation: null, call: null };
const EMPTY_STMT: StmtResult = {
  violation: null,
  fallthrough: { call: null },
  exit: null,
  breakOut: null,
  continueLoop: null,
};

function violationResult(violation: Violation): StmtResult {
  return {
    violation,
    fallthrough: null,
    exit: null,
    breakOut: null,
    continueLoop: null,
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
  return {
    violation: null,
    fallthrough: stmt.fallthrough ? { call: prefix } : null,
    exit: stmt.exit ? { call: prefix } : null,
    breakOut: stmt.breakOut ? { call: prefix } : null,
    continueLoop: stmt.continueLoop ? { call: prefix } : null,
  };
}

function analyzeHandlerBody(
  fn: FunctionNode,
  comp: ComponentInfo,
  initialShadowed: ReadonlySet<string>,
  visitorKeys: Readonly<Record<string, readonly string[] | undefined>>,
): Violation | null {
  function matchTrackedCall(
    node: TSESTree.CallExpression,
    shadowed: ReadonlySet<string>,
  ): CallHit | null {
    const callee = unwrapExpression(node.callee as TSESTree.Expression);
    if (callee.type === AST_NODE_TYPES.Identifier) {
      if (comp.trackedIdents.has(callee.name) && !shadowed.has(callee.name)) {
        return { node, name: callee.name };
      }
      return null;
    }
    if (
      callee.type === AST_NODE_TYPES.MemberExpression &&
      (!callee.computed || callee.property.type === AST_NODE_TYPES.Literal) &&
      callee.object.type === AST_NODE_TYPES.Identifier &&
      (callee.object.name === comp.propsParamName ||
        callee.object.name === comp.restParamName) &&
      !shadowed.has(callee.object.name)
    ) {
      const propName = getPropertyKeyName(callee.property);
      if (propName && comp.trackedProps.has(propName)) {
        return { node, name: `${callee.object.name}.${propName}` };
      }
    }
    return null;
  }

  function analyzeExpr(
    node: TSESTree.Node | null | undefined,
    shadowed: ReadonlySet<string>,
  ): ExprResult {
    if (!node || isFunctionNode(node)) {
      return EMPTY_EXPR;
    }

    switch (node.type) {
      case AST_NODE_TYPES.ConditionalExpression: {
        const test = analyzeExpr(node.test, shadowed);
        if (test.violation) {
          return test;
        }
        const cons = analyzeExpr(node.consequent, shadowed);
        if (cons.violation) {
          return cons;
        }
        const alt = analyzeExpr(node.alternate, shadowed);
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
        const calleeRes = analyzeExpr(node.callee, shadowed);
        if (calleeRes.violation) {
          return calleeRes;
        }
        cur = calleeRes.call;

        for (const arg of node.arguments) {
          const argRes = analyzeExpr(arg, shadowed);
          if (argRes.violation) {
            return argRes;
          }
          const combined = combineCalls(cur, argRes.call);
          if (combined.violation) {
            return combined;
          }
          cur = combined.call;
        }

        const selfHit = matchTrackedCall(node, shadowed);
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
          const childRes = analyzeExpr(child, shadowed);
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
    shadowed: ReadonlySet<string>,
  ): StmtResult {
    const blockShadowed = extendShadowedWithBlock(shadowed, stmts);
    let curCall: CallHit | null = null;
    let reachable = true;
    let exit: PathState = null;
    let breakOut: PathState = null;
    let continueLoop: PathState = null;

    for (const stmt of stmts) {
      if (!reachable) {
        break;
      }
      const res = analyzeStmt(stmt, blockShadowed);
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
    };
  }

  function analyzeLoop(args: {
    readonly initExpr?: TSESTree.Node | null;
    readonly testExpr?: TSESTree.Expression | null;
    readonly updateExpr?: TSESTree.Expression | null;
    readonly postTest?: boolean;
    readonly body: TSESTree.Statement;
    readonly shadowed: ReadonlySet<string>;
  }): StmtResult {
    const { shadowed } = args;
    const initRes = analyzeExpr(args.initExpr, shadowed);
    if (initRes.violation) {
      return violationResult(initRes.violation);
    }
    const testRes = analyzeExpr(args.testExpr, shadowed);
    if (testRes.violation) {
      return violationResult(testRes.violation);
    }
    const entryRes = args.postTest
      ? initRes
      : combineCalls(initRes.call, testRes.call);
    if (entryRes.violation) {
      return violationResult(entryRes.violation);
    }

    const bodyRes = analyzeStmt(args.body, shadowed);
    if (bodyRes.violation) {
      return bodyRes;
    }

    const updateRes = analyzeExpr(args.updateExpr, shadowed);
    if (updateRes.violation) {
      return violationResult(updateRes.violation);
    }

    // Any path that loops back (fallthrough or continue) evaluates test/body/update
    // across multiple iterations; any tracked call on that cycle fires repeatedly.
    const nextIterPath = mergeBranchPath(
      bodyRes.fallthrough,
      bodyRes.continueLoop,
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

    // First-iteration exit via `break` or `return`/`throw` combines with entry calls.
    const entryCall = entryRes.call;
    if (bodyRes.breakOut) {
      const comb = combineCalls(entryCall, bodyRes.breakOut.call);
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

    // For do..while whose body always exits via break/return, normal post-test exit
    // is unreachable; otherwise normal termination can carry entryCall.
    const normalTermination: PathState =
      args.postTest && nextIterPath === null ? null : { call: entryCall };
    const postLoopFallthrough = mergeBranchPath(
      normalTermination,
      bodyRes.breakOut ? { call: entryCall ?? bodyRes.breakOut.call } : null,
    );

    return {
      violation: null,
      fallthrough: postLoopFallthrough,
      exit: bodyRes.exit ? { call: entryCall ?? bodyRes.exit.call } : null,
      breakOut: null,
      continueLoop: null,
    };
  }

  function analyzeStmt(
    stmt: TSESTree.Statement,
    shadowed: ReadonlySet<string>,
  ): StmtResult {
    switch (stmt.type) {
      case AST_NODE_TYPES.BlockStatement: {
        return analyzeStmtList(stmt.body, shadowed);
      }

      case AST_NODE_TYPES.EmptyStatement:
      case AST_NODE_TYPES.FunctionDeclaration:
      case AST_NODE_TYPES.TSTypeAliasDeclaration:
      case AST_NODE_TYPES.TSInterfaceDeclaration: {
        return EMPTY_STMT;
      }

      case AST_NODE_TYPES.ExpressionStatement: {
        const res = analyzeExpr(stmt.expression, shadowed);
        if (res.violation) {
          return violationResult(res.violation);
        }
        return {
          violation: null,
          fallthrough: { call: res.call },
          exit: null,
          breakOut: null,
          continueLoop: null,
        };
      }

      case AST_NODE_TYPES.VariableDeclaration: {
        let cur: CallHit | null = null;
        for (const decl of stmt.declarations) {
          const res = analyzeExpr(decl.init, shadowed);
          if (res.violation) {
            return violationResult(res.violation);
          }
          const comb = combineCalls(cur, res.call);
          if (comb.violation) {
            return violationResult(comb.violation);
          }
          cur = comb.call;
        }
        return {
          violation: null,
          fallthrough: { call: cur },
          exit: null,
          breakOut: null,
          continueLoop: null,
        };
      }

      case AST_NODE_TYPES.ReturnStatement:
      case AST_NODE_TYPES.ThrowStatement: {
        const res = analyzeExpr(stmt.argument, shadowed);
        if (res.violation) {
          return violationResult(res.violation);
        }
        return {
          violation: null,
          fallthrough: null,
          exit: { call: res.call },
          breakOut: null,
          continueLoop: null,
        };
      }

      case AST_NODE_TYPES.BreakStatement: {
        return {
          violation: null,
          fallthrough: null,
          exit: null,
          breakOut: stmt.label ? null : { call: null },
          continueLoop: null,
        };
      }

      case AST_NODE_TYPES.ContinueStatement: {
        return {
          violation: null,
          fallthrough: null,
          exit: null,
          breakOut: null,
          continueLoop: stmt.label ? null : { call: null },
        };
      }

      case AST_NODE_TYPES.IfStatement: {
        const test = analyzeExpr(stmt.test, shadowed);
        if (test.violation) {
          return violationResult(test.violation);
        }
        const cons = prependCallToStmt(
          test.call,
          analyzeStmt(stmt.consequent, shadowed),
        );
        if (cons.violation) {
          return cons;
        }
        const altRaw = stmt.alternate
          ? analyzeStmt(stmt.alternate, shadowed)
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
        };
      }

      case AST_NODE_TYPES.SwitchStatement: {
        const disc = analyzeExpr(stmt.discriminant, shadowed);
        if (disc.violation) {
          return violationResult(disc.violation);
        }

        const switchShadowed = extendShadowedWithBlock(
          shadowed,
          stmt.cases.flatMap((c) => c.consequent),
        );
        let hasDefault = false;
        let carryFallthrough: PathState = null;
        let postSwitch: PathState = null;
        let exit: PathState = null;
        let continueLoop: PathState = null;

        for (const switchCase of stmt.cases) {
          let testCall: CallHit | null = null;
          if (switchCase.test === null) {
            hasDefault = true;
          } else {
            const testRes = analyzeExpr(switchCase.test, switchShadowed);
            if (testRes.violation) {
              return violationResult(testRes.violation);
            }
            testCall = testRes.call;
          }

          const discAndTest = combineCalls(disc.call, testCall);
          if (discAndTest.violation) {
            return violationResult(discAndTest.violation);
          }

          // Entry into this case can come freshly (disc + case test) or via
          // fallthrough from the preceding case without a break/return.
          const entryCall = carryFallthrough
            ? (carryFallthrough.call ?? discAndTest.call)
            : discAndTest.call;
          const caseRes = prependCallToStmt(
            entryCall,
            analyzeStmtList(switchCase.consequent, switchShadowed),
          );
          if (caseRes.violation) {
            return caseRes;
          }
          exit = mergeBranchPath(exit, caseRes.exit);
          continueLoop = mergeBranchPath(continueLoop, caseRes.continueLoop);
          postSwitch = mergeBranchPath(postSwitch, caseRes.breakOut);
          carryFallthrough = caseRes.fallthrough;
        }

        postSwitch = mergeBranchPath(postSwitch, carryFallthrough);
        if (!hasDefault) {
          postSwitch = mergeBranchPath(postSwitch, { call: disc.call });
        }

        return {
          violation: null,
          fallthrough: postSwitch,
          exit,
          breakOut: null,
          continueLoop,
        };
      }

      case AST_NODE_TYPES.ForStatement: {
        const loopShadowed = extendShadowedWithLoopDecl(shadowed, stmt.init);
        return analyzeLoop({
          initExpr: stmt.init,
          testExpr: stmt.test,
          updateExpr: stmt.update,
          body: stmt.body,
          shadowed: loopShadowed,
        });
      }
      case AST_NODE_TYPES.ForInStatement:
      case AST_NODE_TYPES.ForOfStatement: {
        const loopShadowed = extendShadowedWithLoopDecl(shadowed, stmt.left);
        return analyzeLoop({
          initExpr: stmt.right,
          body: stmt.body,
          shadowed: loopShadowed,
        });
      }
      case AST_NODE_TYPES.WhileStatement: {
        return analyzeLoop({
          testExpr: stmt.test,
          body: stmt.body,
          shadowed,
        });
      }
      case AST_NODE_TYPES.DoWhileStatement: {
        return analyzeLoop({
          testExpr: stmt.test,
          postTest: true,
          body: stmt.body,
          shadowed,
        });
      }

      case AST_NODE_TYPES.TryStatement: {
        const tryRes = analyzeStmt(stmt.block, shadowed);
        if (tryRes.violation) {
          return tryRes;
        }
        let combined = tryRes;
        if (stmt.handler) {
          const catchShadowed = extendShadowedWithPattern(
            shadowed,
            stmt.handler.param,
          );
          const catchRes = analyzeStmt(stmt.handler.body, catchShadowed);
          if (catchRes.violation) {
            return catchRes;
          }
          // Catch may run after a call in `try` threw, or before any call ran.
          const afterTryCall =
            tryRes.fallthrough?.call ??
            tryRes.exit?.call ??
            tryRes.breakOut?.call ??
            tryRes.continueLoop?.call ??
            null;
          const worstCatch = prependCallToStmt(afterTryCall, catchRes);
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
          };
        }
        if (stmt.finalizer) {
          const finRes = analyzeStmt(stmt.finalizer, shadowed);
          if (finRes.violation) {
            return finRes;
          }
          const priorCall =
            combined.fallthrough?.call ??
            combined.exit?.call ??
            combined.breakOut?.call ??
            combined.continueLoop?.call ??
            null;
          const checkedFin = prependCallToStmt(priorCall, finRes);
          if (checkedFin.violation) {
            return checkedFin;
          }
          return {
            violation: null,
            fallthrough:
              combined.fallthrough && finRes.fallthrough
                ? { call: combined.fallthrough.call ?? finRes.fallthrough.call }
                : null,
            exit: mergeBranchPath(
              combined.exit
                ? {
                    call:
                      combined.exit.call ?? finRes.fallthrough?.call ?? null,
                  }
                : null,
              finRes.exit,
            ),
            breakOut: mergeBranchPath(
              combined.breakOut
                ? {
                    call:
                      combined.breakOut.call ??
                      finRes.fallthrough?.call ??
                      null,
                  }
                : null,
              finRes.breakOut,
            ),
            continueLoop: mergeBranchPath(
              combined.continueLoop
                ? {
                    call:
                      combined.continueLoop.call ??
                      finRes.fallthrough?.call ??
                      null,
                  }
                : null,
              finRes.continueLoop,
            ),
          };
        }
        return combined;
      }

      case AST_NODE_TYPES.LabeledStatement: {
        return analyzeStmt(stmt.body, shadowed);
      }

      default: {
        return EMPTY_STMT;
      }
    }
  }

  if (fn.body.type === AST_NODE_TYPES.BlockStatement) {
    return analyzeStmtList(fn.body.body, initialShadowed).violation;
  }
  return analyzeExpr(fn.body, initialShadowed).violation;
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
        const text = context.sourceCode.text;
        if (
          !text.includes("useSet") &&
          !text.includes("useLoadableSet") &&
          !text.includes("ccstate-react")
        ) {
          return;
        }

        const hooks = collectHookBindings(program);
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
              // Do not skip children: nested components are unusual, but still
              // allow nested traversal while distinguishing component boundaries.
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

          function scanHandlers(
            node: TSESTree.Node,
            inheritedShadowed: ReadonlySet<string>,
          ): void {
            if (node !== comp.node && isFunctionNode(node)) {
              if (componentNodes.has(node)) {
                // Separate component; analyzed in its own iteration.
                return;
              }
              const fnNames = collectFunctionScopeNames(node, visitorKeys);
              const nextShadowed = new Set(inheritedShadowed);
              for (const fnName of fnNames) {
                nextShadowed.add(fnName);
              }

              const violation = analyzeHandlerBody(
                node,
                comp,
                nextShadowed,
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
              scanHandlers(node.body, nextShadowed);
              return;
            }

            let scopedShadowed = inheritedShadowed;
            if (
              node !== comp.node.body &&
              node.type === AST_NODE_TYPES.BlockStatement
            ) {
              scopedShadowed = extendShadowedWithBlock(
                inheritedShadowed,
                node.body,
              );
            } else if (node.type === AST_NODE_TYPES.SwitchStatement) {
              scopedShadowed = extendShadowedWithBlock(
                inheritedShadowed,
                node.cases.flatMap((c) => c.consequent),
              );
            } else if (node.type === AST_NODE_TYPES.CatchClause) {
              scopedShadowed = extendShadowedWithPattern(
                inheritedShadowed,
                node.param,
              );
            } else if (node.type === AST_NODE_TYPES.ForStatement) {
              scopedShadowed = extendShadowedWithLoopDecl(
                inheritedShadowed,
                node.init,
              );
            } else if (
              node.type === AST_NODE_TYPES.ForInStatement ||
              node.type === AST_NODE_TYPES.ForOfStatement
            ) {
              scopedShadowed = extendShadowedWithLoopDecl(
                inheritedShadowed,
                node.left,
              );
            }

            visitChildren(node, visitorKeys, (child) => {
              scanHandlers(child, scopedShadowed);
            });
          }

          scanHandlers(comp.node.body, new Set());
        }
      },
    };
  },
});
