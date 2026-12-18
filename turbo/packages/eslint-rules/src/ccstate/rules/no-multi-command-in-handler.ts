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

interface StmtResult {
  readonly violation: Violation | null;
  /** `null` when control flow never falls through (always returns/throws/breaks/continues). */
  readonly fallthrough: { readonly call: CallHit | null } | null;
  /** Non-null if any path inside exits the enclosing function via `return`/`throw` after a call. */
  readonly exitCall: CallHit | null;
  /** Non-null if any path exits the innermost switch/loop via unlabelled `break`. */
  readonly breakOut: { readonly call: CallHit | null } | null;
  /** Non-null if any path jumps to the next iteration via unlabelled `continue`. */
  readonly continueLoop: { readonly call: CallHit | null } | null;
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
    current.type === AST_NODE_TYPES.TSTypeAssertion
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
      // Do not collect hook bindings from nested functions, but still scan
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

function collectLocallyDeclaredNames(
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

  function scan(node: TSESTree.Node): void {
    if (node !== fn.body && isFunctionNode(node)) {
      if (node.type === AST_NODE_TYPES.FunctionDeclaration && node.id) {
        names.add(node.id.name);
      }
      return;
    }
    if (node.type === AST_NODE_TYPES.VariableDeclarator) {
      extractPatternIdentifiers(node.id, names);
    } else if (node.type === AST_NODE_TYPES.CatchClause && node.param) {
      extractPatternIdentifiers(node.param, names);
    }
    visitChildren(node, visitorKeys, scan);
  }

  scan(fn.body);
  return names;
}

const EMPTY_EXPR: ExprResult = { violation: null, call: null };
const EMPTY_STMT: StmtResult = {
  violation: null,
  fallthrough: { call: null },
  exitCall: null,
  breakOut: null,
  continueLoop: null,
};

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

function mergeBranchPath(
  a: { readonly call: CallHit | null } | null,
  b: { readonly call: CallHit | null } | null,
): { readonly call: CallHit | null } | null {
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
  if (stmt.exitCall) {
    return {
      violation: { kind: "sequence", first: prefix, second: stmt.exitCall },
      fallthrough: null,
      exitCall: prefix,
      breakOut: null,
      continueLoop: null,
    };
  }
  if (stmt.breakOut?.call) {
    return {
      violation: {
        kind: "sequence",
        first: prefix,
        second: stmt.breakOut.call,
      },
      fallthrough: null,
      exitCall: null,
      breakOut: { call: prefix },
      continueLoop: null,
    };
  }
  if (stmt.continueLoop?.call) {
    return {
      violation: {
        kind: "sequence",
        first: prefix,
        second: stmt.continueLoop.call,
      },
      fallthrough: null,
      exitCall: null,
      breakOut: null,
      continueLoop: { call: prefix },
    };
  }
  if (stmt.fallthrough?.call) {
    return {
      violation: {
        kind: "sequence",
        first: prefix,
        second: stmt.fallthrough.call,
      },
      fallthrough: { call: prefix },
      exitCall: null,
      breakOut: null,
      continueLoop: null,
    };
  }
  return {
    violation: null,
    fallthrough: stmt.fallthrough ? { call: prefix } : null,
    exitCall: stmt.fallthrough ? null : prefix,
    breakOut: stmt.breakOut ? { call: prefix } : null,
    continueLoop: stmt.continueLoop ? { call: prefix } : null,
  };
}

function analyzeHandlerBody(
  fn: FunctionNode,
  comp: ComponentInfo,
  shadowed: ReadonlySet<string>,
  visitorKeys: Readonly<Record<string, readonly string[] | undefined>>,
): Violation | null {
  function matchTrackedCall(node: TSESTree.CallExpression): CallHit | null {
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

  function analyzeExpr(node: TSESTree.Node | null | undefined): ExprResult {
    if (!node || isFunctionNode(node)) {
      return EMPTY_EXPR;
    }

    switch (node.type) {
      case AST_NODE_TYPES.ConditionalExpression: {
        const test = analyzeExpr(node.test);
        if (test.violation) {
          return test;
        }
        const cons = analyzeExpr(node.consequent);
        if (cons.violation) {
          return cons;
        }
        const alt = analyzeExpr(node.alternate);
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
        const calleeRes = analyzeExpr(node.callee);
        if (calleeRes.violation) {
          return calleeRes;
        }
        cur = calleeRes.call;

        for (const arg of node.arguments) {
          const argRes = analyzeExpr(arg);
          if (argRes.violation) {
            return argRes;
          }
          const combined = combineCalls(cur, argRes.call);
          if (combined.violation) {
            return combined;
          }
          cur = combined.call;
        }

        const selfHit = matchTrackedCall(node);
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
          const childRes = analyzeExpr(child);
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

  function analyzeStmtList(stmts: readonly TSESTree.Statement[]): StmtResult {
    let curCall: CallHit | null = null;
    let reachable = true;
    let exitCall: CallHit | null = null;
    let breakOut: { readonly call: CallHit | null } | null = null;
    let continueLoop: { readonly call: CallHit | null } | null = null;

    for (const stmt of stmts) {
      if (!reachable) {
        break;
      }
      const res = analyzeStmt(stmt);
      if (res.violation) {
        return res;
      }
      if (res.exitCall) {
        const comb = combineCalls(curCall, res.exitCall);
        if (comb.violation) {
          return {
            violation: comb.violation,
            fallthrough: null,
            exitCall: comb.call,
            breakOut: null,
            continueLoop: null,
          };
        }
        exitCall = exitCall ?? comb.call;
      }
      if (res.breakOut) {
        const comb = combineCalls(curCall, res.breakOut.call);
        if (comb.violation) {
          return {
            violation: comb.violation,
            fallthrough: null,
            exitCall: null,
            breakOut: { call: comb.call },
            continueLoop: null,
          };
        }
        breakOut = mergeBranchPath(breakOut, { call: comb.call });
      }
      if (res.continueLoop) {
        const comb = combineCalls(curCall, res.continueLoop.call);
        if (comb.violation) {
          return {
            violation: comb.violation,
            fallthrough: null,
            exitCall: null,
            breakOut: null,
            continueLoop: { call: comb.call },
          };
        }
        continueLoop = mergeBranchPath(continueLoop, { call: comb.call });
      }
      if (res.fallthrough === null) {
        reachable = false;
      } else {
        const comb = combineCalls(curCall, res.fallthrough.call);
        if (comb.violation) {
          return {
            violation: comb.violation,
            fallthrough: { call: comb.call },
            exitCall: null,
            breakOut: null,
            continueLoop: null,
          };
        }
        curCall = comb.call;
      }
    }

    return {
      violation: null,
      fallthrough: reachable ? { call: curCall } : null,
      exitCall,
      breakOut,
      continueLoop,
    };
  }

  function analyzeLoop(
    prefixExprs: readonly (TSESTree.Node | null | undefined)[],
    body: TSESTree.Statement,
    updateExpr?: TSESTree.Expression | null,
  ): StmtResult {
    let prefixCall: CallHit | null = null;
    for (const expr of prefixExprs) {
      const res = analyzeExpr(expr);
      if (res.violation) {
        return {
          violation: res.violation,
          fallthrough: null,
          exitCall: null,
          breakOut: null,
          continueLoop: null,
        };
      }
      const comb = combineCalls(prefixCall, res.call);
      if (comb.violation) {
        return {
          violation: comb.violation,
          fallthrough: null,
          exitCall: null,
          breakOut: null,
          continueLoop: null,
        };
      }
      prefixCall = comb.call;
    }

    const bodyRes = analyzeStmt(body);
    if (bodyRes.violation) {
      return bodyRes;
    }

    const updateRes = analyzeExpr(updateExpr);
    if (updateRes.violation) {
      return {
        violation: updateRes.violation,
        fallthrough: null,
        exitCall: null,
        breakOut: null,
        continueLoop: null,
      };
    }

    // Any path that loops back (fallthrough or continue) with a tracked call
    // can invoke that setter on multiple iterations.
    const nextIterPath = mergeBranchPath(
      bodyRes.fallthrough,
      bodyRes.continueLoop,
    );
    if (nextIterPath) {
      const iterCombined = combineCalls(nextIterPath.call, updateRes.call);
      if (iterCombined.violation) {
        return {
          violation: iterCombined.violation,
          fallthrough: null,
          exitCall: null,
          breakOut: null,
          continueLoop: null,
        };
      }
      if (iterCombined.call) {
        return {
          violation: {
            kind: "loop",
            first: iterCombined.call,
            second: iterCombined.call,
          },
          fallthrough: null,
          exitCall: null,
          breakOut: null,
          continueLoop: null,
        };
      }
    }

    // Loop finishes via normal termination (0+ iterations) or `break`.
    const postLoopFallthrough = mergeBranchPath(
      { call: prefixCall },
      bodyRes.breakOut
        ? { call: combineCalls(prefixCall, bodyRes.breakOut.call).call }
        : null,
    );
    if (prefixCall && bodyRes.breakOut?.call) {
      return {
        violation: {
          kind: "sequence",
          first: prefixCall,
          second: bodyRes.breakOut.call,
        },
        fallthrough: null,
        exitCall: null,
        breakOut: null,
        continueLoop: null,
      };
    }
    if (prefixCall && bodyRes.exitCall) {
      return {
        violation: {
          kind: "sequence",
          first: prefixCall,
          second: bodyRes.exitCall,
        },
        fallthrough: null,
        exitCall: prefixCall,
        breakOut: null,
        continueLoop: null,
      };
    }

    return {
      violation: null,
      fallthrough: postLoopFallthrough,
      exitCall: bodyRes.exitCall,
      breakOut: null,
      continueLoop: null,
    };
  }

  function analyzeStmt(stmt: TSESTree.Statement): StmtResult {
    switch (stmt.type) {
      case AST_NODE_TYPES.BlockStatement: {
        return analyzeStmtList(stmt.body);
      }

      case AST_NODE_TYPES.EmptyStatement:
      case AST_NODE_TYPES.FunctionDeclaration:
      case AST_NODE_TYPES.TSTypeAliasDeclaration:
      case AST_NODE_TYPES.TSInterfaceDeclaration: {
        return EMPTY_STMT;
      }

      case AST_NODE_TYPES.ExpressionStatement: {
        const res = analyzeExpr(stmt.expression);
        return {
          violation: res.violation,
          fallthrough: { call: res.call },
          exitCall: null,
          breakOut: null,
          continueLoop: null,
        };
      }

      case AST_NODE_TYPES.VariableDeclaration: {
        let cur: CallHit | null = null;
        for (const decl of stmt.declarations) {
          const res = analyzeExpr(decl.init);
          if (res.violation) {
            return {
              violation: res.violation,
              fallthrough: null,
              exitCall: null,
              breakOut: null,
              continueLoop: null,
            };
          }
          const comb = combineCalls(cur, res.call);
          if (comb.violation) {
            return {
              violation: comb.violation,
              fallthrough: null,
              exitCall: null,
              breakOut: null,
              continueLoop: null,
            };
          }
          cur = comb.call;
        }
        return {
          violation: null,
          fallthrough: { call: cur },
          exitCall: null,
          breakOut: null,
          continueLoop: null,
        };
      }

      case AST_NODE_TYPES.ReturnStatement:
      case AST_NODE_TYPES.ThrowStatement: {
        const res = analyzeExpr(stmt.argument);
        return {
          violation: res.violation,
          fallthrough: null,
          exitCall: res.call,
          breakOut: null,
          continueLoop: null,
        };
      }

      case AST_NODE_TYPES.BreakStatement: {
        return {
          violation: null,
          fallthrough: null,
          exitCall: null,
          breakOut: stmt.label ? null : { call: null },
          continueLoop: null,
        };
      }

      case AST_NODE_TYPES.ContinueStatement: {
        return {
          violation: null,
          fallthrough: null,
          exitCall: null,
          breakOut: null,
          continueLoop: stmt.label ? null : { call: null },
        };
      }

      case AST_NODE_TYPES.IfStatement: {
        const test = analyzeExpr(stmt.test);
        if (test.violation) {
          return {
            violation: test.violation,
            fallthrough: null,
            exitCall: null,
            breakOut: null,
            continueLoop: null,
          };
        }
        const cons = prependCallToStmt(test.call, analyzeStmt(stmt.consequent));
        if (cons.violation) {
          return cons;
        }
        const altRaw = stmt.alternate
          ? analyzeStmt(stmt.alternate)
          : EMPTY_STMT;
        const alt = prependCallToStmt(test.call, altRaw);
        if (alt.violation) {
          return alt;
        }
        return {
          violation: null,
          fallthrough: mergeBranchPath(cons.fallthrough, alt.fallthrough),
          exitCall: cons.exitCall ?? alt.exitCall,
          breakOut: mergeBranchPath(cons.breakOut, alt.breakOut),
          continueLoop: mergeBranchPath(cons.continueLoop, alt.continueLoop),
        };
      }

      case AST_NODE_TYPES.SwitchStatement: {
        const disc = analyzeExpr(stmt.discriminant);
        if (disc.violation) {
          return {
            violation: disc.violation,
            fallthrough: null,
            exitCall: null,
            breakOut: null,
            continueLoop: null,
          };
        }

        let hasDefault = false;
        let carryFallthrough: { readonly call: CallHit | null } | null = null;
        let postSwitch: { readonly call: CallHit | null } | null = null;
        let exitCall: CallHit | null = null;
        let continueLoop: { readonly call: CallHit | null } | null = null;

        for (const switchCase of stmt.cases) {
          if (switchCase.test === null) {
            hasDefault = true;
          } else {
            const testRes = analyzeExpr(switchCase.test);
            if (testRes.violation) {
              return {
                violation: testRes.violation,
                fallthrough: null,
                exitCall: null,
                breakOut: null,
                continueLoop: null,
              };
            }
          }

          // Entry into this case can come freshly (disc.call) or via fallthrough
          // from the preceding case without a break/return.
          const entryCall = carryFallthrough
            ? (carryFallthrough.call ?? disc.call)
            : disc.call;
          const caseRes = prependCallToStmt(
            entryCall,
            analyzeStmtList(switchCase.consequent),
          );
          if (caseRes.violation) {
            return caseRes;
          }
          exitCall = exitCall ?? caseRes.exitCall;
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
          exitCall,
          breakOut: null,
          continueLoop,
        };
      }

      case AST_NODE_TYPES.ForStatement: {
        return analyzeLoop([stmt.init, stmt.test], stmt.body, stmt.update);
      }
      case AST_NODE_TYPES.ForInStatement:
      case AST_NODE_TYPES.ForOfStatement: {
        return analyzeLoop([stmt.right], stmt.body);
      }
      case AST_NODE_TYPES.WhileStatement:
      case AST_NODE_TYPES.DoWhileStatement: {
        return analyzeLoop([stmt.test], stmt.body);
      }

      case AST_NODE_TYPES.TryStatement: {
        const tryRes = analyzeStmt(stmt.block);
        if (tryRes.violation) {
          return tryRes;
        }
        let combined = tryRes;
        if (stmt.handler) {
          const catchRes = analyzeStmt(stmt.handler.body);
          if (catchRes.violation) {
            return catchRes;
          }
          // Catch may run after a call in `try` threw, or before any call ran.
          const afterTryCall = tryRes.fallthrough?.call ?? tryRes.exitCall;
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
            exitCall: tryRes.exitCall ?? worstCatch.exitCall,
            breakOut: mergeBranchPath(tryRes.breakOut, worstCatch.breakOut),
            continueLoop: mergeBranchPath(
              tryRes.continueLoop,
              worstCatch.continueLoop,
            ),
          };
        }
        if (stmt.finalizer) {
          const finRes = analyzeStmt(stmt.finalizer);
          if (finRes.violation) {
            return finRes;
          }
          const priorCall =
            combined.fallthrough?.call ??
            combined.exitCall ??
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
            exitCall: combined.exitCall ?? finRes.exitCall,
            breakOut: combined.breakOut ?? finRes.breakOut,
            continueLoop: combined.continueLoop ?? finRes.continueLoop,
          };
        }
        return combined;
      }

      case AST_NODE_TYPES.LabeledStatement: {
        return analyzeStmt(stmt.body);
      }

      default: {
        return EMPTY_STMT;
      }
    }
  }

  if (fn.body.type === AST_NODE_TYPES.BlockStatement) {
    return analyzeStmtList(fn.body.body).violation;
  }
  return analyzeExpr(fn.body).violation;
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
                buildComponentInfo(node, name, hooks, visitorKeys),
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
              const localNames = collectLocallyDeclaredNames(node, visitorKeys);
              const nextShadowed = new Set(inheritedShadowed);
              for (const localName of localNames) {
                nextShadowed.add(localName);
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

              // Continue scanning deeper nested callbacks independently.
              visitChildren(node.body, visitorKeys, (child) => {
                scanHandlers(child, nextShadowed);
              });
              return;
            }

            visitChildren(node, visitorKeys, (child) => {
              scanHandlers(child, inheritedShadowed);
            });
          }

          scanHandlers(comp.node.body, new Set());
        }
      },
    };
  },
});
