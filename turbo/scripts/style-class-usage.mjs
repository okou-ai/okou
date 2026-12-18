import { resolve } from "node:path";

import ts from "typescript";

const CLASS_CALLS = new Set([
  "cc",
  "classNames",
  "clb",
  "clsx",
  "cn",
  "cnb",
  "cva",
  "twJoin",
  "twMerge",
  "tv",
]);
const DOM_CLASS_CALLS = new Set([
  "closest",
  "getElementsByClassName",
  "matches",
  "querySelector",
  "querySelectorAll",
]);

function propertyName(node) {
  return ts.isIdentifier(node) ||
    ts.isStringLiteral(node) ||
    ts.isNumericLiteral(node)
    ? node.text
    : undefined;
}

function classArguments(node) {
  if (
    ts.isJsxAttribute(node) &&
    ["class", "className", "contentClassName"].includes(node.name.getText())
  ) {
    return node.initializer === undefined ? [] : [node.initializer];
  }
  if (
    ts.isPropertyAssignment(node) &&
    ["class", "className", "contentClassName"].includes(propertyName(node.name))
  ) {
    return [node.initializer];
  }
  if (
    ts.isBinaryExpression(node) &&
    node.operatorToken.kind === ts.SyntaxKind.EqualsToken &&
    ts.isPropertyAccessExpression(node.left) &&
    node.left.name.text === "className"
  ) {
    return [node.right];
  }
  if (ts.isCallExpression(node)) {
    const callee = node.expression;
    const name = ts.isIdentifier(callee)
      ? callee.text
      : ts.isPropertyAccessExpression(callee)
        ? callee.name.text
        : undefined;
    const classListCall =
      ts.isPropertyAccessExpression(callee) &&
      ts.isPropertyAccessExpression(callee.expression) &&
      callee.expression.name.text === "classList";
    if (CLASS_CALLS.has(name) || DOM_CLASS_CALLS.has(name) || classListCall) {
      return [...node.arguments];
    }
  }
  if (ts.isTaggedTemplateExpression(node) && node.tag.getText() === "tw") {
    return [node.template];
  }
  return undefined;
}

function initializerForReference(node, checker, followFunctions = false) {
  let symbol = checker.getSymbolAtLocation(node);
  if (ts.isElementAccessExpression(node)) {
    const key = checker.getTypeAtLocation(node.argumentExpression);
    if (key.isStringLiteral() || key.isNumberLiteral()) {
      symbol = checker.getPropertyOfType(
        checker.getTypeAtLocation(node.expression),
        String(key.value),
      );
    }
  }
  if (symbol !== undefined && (symbol.flags & ts.SymbolFlags.Alias) !== 0) {
    symbol = checker.getAliasedSymbol(symbol);
  }
  const declaration = symbol?.valueDeclaration;
  if (followFunctions && declaration && ts.isFunctionDeclaration(declaration)) {
    return declaration;
  }
  if (declaration !== undefined && ts.isExportAssignment(declaration)) {
    return declaration.expression;
  }
  if (
    declaration !== undefined &&
    ts.isBindingElement(declaration) &&
    ts.isVariableDeclaration(declaration.parent.parent) &&
    declaration.parent.parent.initializer !== undefined
  ) {
    const key = ts.isArrayBindingPattern(declaration.parent)
      ? String(declaration.parent.elements.indexOf(declaration))
      : propertyName(declaration.propertyName ?? declaration.name);
    if (key !== undefined) {
      const source = checker.getTypeAtLocation(
        declaration.parent.parent.initializer,
      );
      return checker.getPropertyOfType(source, key)?.valueDeclaration
        ?.initializer;
    }
  }
  if (
    declaration !== undefined &&
    (ts.isVariableDeclaration(declaration) ||
      ts.isPropertyAssignment(declaration) ||
      ts.isBindingElement(declaration))
  ) {
    return declaration.initializer;
  }
  return undefined;
}

function collectStrings(
  node,
  checker,
  record,
  ancestors = new Set(),
  followFunctions = false,
) {
  // Cyclic aliases are not strings. Keep the guard path-local so separate
  // consumers of the same constant are still counted independently.
  if (ancestors.has(node)) {
    return;
  }
  const path = new Set(ancestors).add(node);
  const collect = (child) => {
    collectStrings(child, checker, record, path, followFunctions);
  };
  if (
    ts.isStringLiteral(node) ||
    ts.isNoSubstitutionTemplateLiteral(node) ||
    ts.isTemplateHead(node) ||
    ts.isTemplateMiddle(node) ||
    ts.isTemplateTail(node)
  ) {
    record(node.text);
    return;
  }
  if (
    ts.isIdentifier(node) ||
    ts.isPropertyAccessExpression(node) ||
    ts.isElementAccessExpression(node)
  ) {
    const initializer = initializerForReference(node, checker, followFunctions);
    if (initializer !== undefined) {
      collect(initializer);
    } else {
      // Tuple elements and declared literal properties have a bound value but
      // no valueDeclaration initializer in the compiler's symbol table.
      const type = checker.getTypeAtLocation(node);
      for (const member of type.isUnion() ? type.types : [type]) {
        if (member.isStringLiteral()) {
          record(member.value);
        }
      }
    }
    return;
  }
  if (ts.isConditionalExpression(node)) {
    collect(node.whenTrue);
    collect(node.whenFalse);
    return;
  }
  if (
    ts.isBinaryExpression(node) &&
    node.operatorToken.kind === ts.SyntaxKind.AmpersandAmpersandToken
  ) {
    collect(node.right);
    return;
  }
  if (ts.isPropertyAssignment(node)) {
    if (ts.isComputedPropertyName(node.name)) {
      collect(node.name.expression);
    } else {
      record(node.name.text);
    }
    collect(node.initializer);
    return;
  }
  if (ts.isShorthandPropertyAssignment(node)) {
    record(node.name.text);
    return;
  }
  if (ts.isCallExpression(node)) {
    // Class factories can themselves be constants (for example cva(...)).
    const initializer = initializerForReference(
      node.expression,
      checker,
      followFunctions,
    );
    if (
      initializer !== undefined &&
      ((ts.isCallExpression(initializer) &&
        CLASS_CALLS.has(initializer.expression.getText())) ||
        (followFunctions && ts.isFunctionLike(initializer)))
    ) {
      collect(initializer);
    }
    for (const argument of node.arguments) {
      collect(argument);
    }
    return;
  }
  if (followFunctions && ts.isFunctionLike(node)) {
    if (!node.body) return;
    if (!ts.isBlock(node.body)) {
      collect(node.body);
      return;
    }
    const visitReturn = (child) => {
      if (ts.isReturnStatement(child)) {
        if (child.expression) collect(child.expression);
      } else if (!ts.isFunctionLike(child)) {
        ts.forEachChild(child, visitReturn);
      }
    };
    ts.forEachChild(node.body, visitReturn);
    return;
  }
  ts.forEachChild(node, collect);
}

function isBlackColor(value) {
  const color = value.toLowerCase().replaceAll("_", " ").trim();
  if (color === "black") return true;
  if (
    /var\(--(?:foreground|black|(?:gray|neutral|zinc|stone|slate)-(?:800|900|950))\)/u.test(
      color,
    )
  ) {
    return true;
  }
  const hex = /^#([\da-f]{3,4}|[\da-f]{6}|[\da-f]{8})$/u.exec(color)?.[1];
  if (hex) {
    const expanded =
      hex.length <= 4 ? [...hex].map((digit) => digit + digit).join("") : hex;
    const channels = [0, 2, 4].map((offset) => {
      return Number.parseInt(expanded.slice(offset, offset + 2), 16);
    });
    const alpha =
      expanded.length === 8 ? Number.parseInt(expanded.slice(6), 16) / 255 : 1;
    return (
      alpha >= 0.8 &&
      Math.max(...channels) <= 64 &&
      Math.max(...channels) - Math.min(...channels) <= 12
    );
  }
  const functional = /^(rgba?|hsla?)\(([^)]+)\)$/u.exec(color);
  if (functional) {
    const parts = functional[2].trim().split(/[\s,/]+/u);
    if (parts.length < 3 || parts.some((part) => !/^[\d.]+%?$/u.test(part)))
      return false;
    const alpha =
      parts[3] === undefined
        ? 1
        : Number.parseFloat(parts[3]) / (parts[3].endsWith("%") ? 100 : 1);
    if (functional[1].startsWith("hsl")) {
      return (
        alpha >= 0.8 &&
        Number.parseFloat(parts[1]) <= 10 &&
        Number.parseFloat(parts[2]) <= 25
      );
    }
    const channels = parts.slice(0, 3).map((part) => {
      return Number.parseFloat(part) * (part.endsWith("%") ? 2.55 : 1);
    });
    return (
      alpha >= 0.8 &&
      Math.max(...channels) <= 64 &&
      Math.max(...channels) - Math.min(...channels) <= 12
    );
  }
  return false;
}

function isBlackBackground(token) {
  // Strip variants only before the utility, keeping colons inside arbitrary colors.
  const utility = token.replace(/^.*:(?=!?bg-)/u, "").replace(/^!|!$/gu, "");
  if (!utility.startsWith("bg-")) return false;
  let fill = utility.slice(3);
  const opacity = /\/(\[[\d.]+%?\]|[\d.]+%?)$/u.exec(fill);
  if (opacity) {
    const value = opacity[1].replace(/^\[|\]$/gu, "");
    const alpha =
      Number.parseFloat(value) /
      (value.endsWith("%") || !opacity[1].startsWith("[") ? 100 : 1);
    if (alpha < 0.8) return false;
    fill = fill.slice(0, opacity.index);
  }
  if (
    /^(?:foreground(?:-(?:hover|pressed))?|black|(?:gray|neutral|zinc|stone|slate)-(?:800|900|950))$/u.test(
      fill,
    )
  ) {
    return true;
  }
  if (fill.startsWith("[") && fill.endsWith("]")) {
    return isBlackColor(fill.slice(1, -1).replace(/^color:/u, ""));
  }
  return /^\(--(?:foreground|black)\)$/u.test(fill);
}

function objectProperties(node, checker, seen = new Set()) {
  if (!node || seen.has(node)) return [];
  const path = new Set(seen).add(node);
  if (ts.isIdentifier(node) || ts.isPropertyAccessExpression(node)) {
    return objectProperties(
      initializerForReference(node, checker),
      checker,
      path,
    );
  }
  if (ts.isJsxExpression(node))
    return objectProperties(node.expression, checker, path);
  if (
    ts.isAsExpression(node) ||
    ts.isSatisfiesExpression(node) ||
    ts.isParenthesizedExpression(node)
  ) {
    return objectProperties(node.expression, checker, path);
  }
  if (!ts.isObjectLiteralExpression(node)) return [];
  return node.properties.flatMap((property) => {
    return ts.isSpreadAssignment(property)
      ? objectProperties(property.expression, checker, path)
      : [property];
  });
}

function buttonColorIssues(source, checker, file) {
  const issues = [];
  function visit(node) {
    if (ts.isJsxOpeningElement(node) || ts.isJsxSelfClosingElement(node)) {
      const tag = node.tagName.getText(source);
      const imported = checker
        .getSymbolAtLocation(node.tagName)
        ?.declarations?.find(ts.isImportSpecifier);
      const component = imported?.propertyName?.text ?? tag;
      const role = node.attributes.properties.find((attribute) => {
        return ts.isJsxAttribute(attribute) && attribute.name.text === "role";
      });
      const inputType = node.attributes.properties.find((attribute) => {
        return ts.isJsxAttribute(attribute) && attribute.name.text === "type";
      })?.initializer;
      const button =
        tag === "button" ||
        (tag === "input" &&
          inputType &&
          ts.isStringLiteral(inputType) &&
          ["button", "submit", "reset"].includes(inputType.text)) ||
        /(?:Button|ButtonBase|ButtonPrimitive)$/u.test(component) ||
        (role?.initializer &&
          ts.isStringLiteral(role.initializer) &&
          role.initializer.text === "button");
      const link = tag === "a" || /(?:^|\.)Link$/u.test(tag);
      const attributes = node.attributes.properties.flatMap((attribute) => {
        return ts.isJsxSpreadAttribute(attribute)
          ? objectProperties(attribute.expression, checker)
          : [attribute];
      });
      for (const attribute of attributes) {
        if (
          (!ts.isJsxAttribute(attribute) &&
            !ts.isPropertyAssignment(attribute)) ||
          !attribute.initializer ||
          !["class", "className", "style"].includes(
            propertyName(attribute.name),
          )
        )
          continue;
        const report = (fill) => {
          issues.push({
            type: "button-color",
            file,
            line:
              source.getLineAndCharacterOfPosition(attribute.getStart(source))
                .line + 1,
            message: `Black button fill \`${fill}\` overrides the theme. Use the shared Button default or buttonVariants() with bg-primary/text-primary-foreground instead.`,
          });
        };
        if (propertyName(attribute.name) === "style") {
          if (!button) continue;
          for (const property of objectProperties(
            attribute.initializer,
            checker,
          )) {
            if (
              !ts.isPropertyAssignment(property) ||
              !["background", "backgroundColor"].includes(
                propertyName(property.name),
              )
            )
              continue;
            collectStrings(
              property.initializer,
              checker,
              (color) => {
                if (isBlackColor(color)) report(color);
              },
              new Set(),
              true,
            );
          }
          continue;
        }
        const contents = [];
        collectStrings(
          attribute.initializer,
          checker,
          (text) => contents.push(text),
          new Set(),
          true,
        );
        const classes = contents.flatMap((text) => text.split(/\s+/u));
        const buttonLink =
          link &&
          (/buttonVariants/u.test(attribute.initializer.getText(source)) ||
            classes.some((token) =>
              /^(?:text-background|text-white|text-primary-foreground)$/u.test(
                token,
              ),
            ));
        if (!button && !buttonLink) continue;
        const black = classes.find(isBlackBackground);
        if (black) {
          report(black);
        }
      }
    }
    ts.forEachChild(node, visit);
  }
  visit(source);
  return issues;
}

function classStringContents(sourceFile, checker) {
  const contents = [];
  function visit(node) {
    const argumentsToCollect = classArguments(node);
    if (argumentsToCollect !== undefined) {
      for (const argument of argumentsToCollect) {
        collectStrings(argument, checker, (text) => contents.push(text));
      }
      // A cn() call nested inside className is the same consumer, not a second
      // dependency. Separate class attributes each traverse their aliases.
      return;
    }
    ts.forEachChild(node, visit);
  }
  visit(sourceFile);
  return contents;
}

function countClassTokens(contents, tokens) {
  const counts = {};
  for (const token of tokens) {
    let count = 0;
    for (const content of contents) {
      let offset = content.indexOf(token);
      while (offset !== -1) {
        const before = content.charAt(offset - 1);
        const after = content.charAt(offset + token.length);
        if (!/[A-Za-z0-9_-]/.test(before) && !/[A-Za-z0-9_-]/.test(after)) {
          count += 1;
        }
        offset = content.indexOf(token, offset + Math.max(token.length, 1));
      }
    }
    if (count > 0) {
      counts[token] = count;
    }
  }
  return counts;
}

export function collectSourceStyleUsage(root, files, tokens) {
  // Bind the in-scope source graph for lexical scopes, imports, and re-exports.
  // No type checking or dependency/library loading is needed for initializers.
  const program = ts.createProgram(
    files.map((file) => resolve(root, file)),
    {
      noLib: true,
      noResolve: true,
      jsx: ts.JsxEmit.Preserve,
      module: ts.ModuleKind.ESNext,
      moduleResolution: ts.ModuleResolutionKind.Bundler,
    },
  );
  const checker = program.getTypeChecker();
  const usages = {};
  const buttonIssues = [];
  for (const file of files) {
    const source = program.getSourceFile(resolve(root, file));
    const counts = countClassTokens(
      classStringContents(source, checker),
      tokens,
    );
    if (Object.keys(counts).length > 0) {
      usages[file] = counts;
    }
    buttonIssues.push(...buttonColorIssues(source, checker, file));
  }
  return { classUsages: usages, buttonIssues };
}
