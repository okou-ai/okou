import { AST_NODE_TYPES, type TSESTree } from "@typescript-eslint/utils";
import { createRule } from "../utils.ts";

type Opening = TSESTree.JSXOpeningElement;

function prop(node: Opening, name: string) {
  return node.attributes.find(
    (attr): attr is TSESTree.JSXAttribute =>
      attr.type === AST_NODE_TYPES.JSXAttribute && attr.name.name === name,
  );
}

function value(node: Opening, name: string) {
  const attr = prop(node, name)?.value;
  return attr?.type === AST_NODE_TYPES.JSXExpressionContainer
    ? attr.expression
    : attr;
}

function literal(node: Opening, name: string) {
  const v = value(node, name);
  return v?.type === AST_NODE_TYPES.Literal && typeof v.value === "string"
    ? v.value
    : undefined;
}

// Follow conditional icons and the icon prop, stopping at the first component.
// Base UI can mount the button via render={<Button ... />} on a trigger.
function owner(icon: Opening): Opening | undefined {
  let parent: TSESTree.Node | undefined = icon.parent.parent;
  while (parent) {
    if (parent.type === AST_NODE_TYPES.JSXOpeningElement) {
      return parent;
    }
    if (parent.type === AST_NODE_TYPES.JSXElement) {
      const opening = parent.openingElement;
      const render = value(opening, "render");
      return render?.type === AST_NODE_TYPES.JSXElement
        ? render.openingElement
        : opening;
    }
    parent = parent.parent;
  }
  return undefined;
}

// The 24px inline disclosure and 40px image overlay have their own geometry.
const ACTION_SIZES = new Set(["icon-xs", "icon-sm", "icon"]);

function isIconButton(node: Opening) {
  if (node.name.type !== AST_NODE_TYPES.JSXIdentifier) {
    return false;
  }
  const tag = node.name.name;
  return (
    tag === "ChatHeaderIconButton" ||
    tag === "PanelAction" ||
    (tag === "Button" &&
      literal(node, "variant") === "quiet" &&
      ACTION_SIZES.has(literal(node, "size") ?? ""))
  );
}

// Leave state colors, whole-button visibility, animations and touch targets alone.
const INK =
  /(?<![\w:/-])(?:text-(?:gray-\d+|foreground|\[|black|white)|opacity-(?!0\b|100\b)\d+)/;
const GLYPH = /(?<![\w-])(?:size|h|w|stroke|text|opacity)-/;
const SVG_OVERRIDE = /\[&[_>]svg\]:!?(?:size|h|w|stroke|text|opacity)-/;

export default createRule({
  name: "icon-button-style",
  defaultOptions: [],
  meta: {
    type: "problem",
    docs: {
      description:
        "Keep quiet icon button size, color and stroke on the shared control.",
      recommended: true,
    },
    schema: [],
    messages: {
      iconStyle:
        "Remove the icon override. Use iconSize on Button (sm 16px, md 18px, lg 20px) and let the icon inherit the control's color and shared stroke.",
    },
  },
  create(context) {
    const icons = new Set<string>();
    const checked = new Set<Opening>();
    return {
      ImportDeclaration(node) {
        if (node.source.value === "lucide-react") {
          for (const specifier of node.specifiers) {
            icons.add(specifier.local.name);
          }
        }
      },
      JSXOpeningElement(node) {
        if (
          node.name.type !== AST_NODE_TYPES.JSXIdentifier ||
          !icons.has(node.name.name)
        ) {
          return;
        }
        const button = owner(node);
        if (!button || !isIconButton(button)) {
          return;
        }
        for (const key of [
          "size",
          "width",
          "height",
          "strokeWidth",
          "stroke",
          "color",
          "opacity",
          "style",
          "className",
        ]) {
          const attr = prop(node, key);
          if (
            attr &&
            (key !== "className" ||
              GLYPH.test(context.sourceCode.getText(attr)))
          ) {
            context.report({ node: attr, messageId: "iconStyle" });
          }
        }
        if (checked.has(button)) {
          return;
        }
        checked.add(button);
        const classes = prop(button, "className");
        if (classes) {
          const text = context.sourceCode.getText(classes);
          if (INK.test(text) || SVG_OVERRIDE.test(text)) {
            context.report({ node: classes, messageId: "iconStyle" });
          }
        }
      },
    };
  },
});
