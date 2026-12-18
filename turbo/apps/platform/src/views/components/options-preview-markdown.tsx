import { cn } from "@okouai/ui";
import type { Element } from "hast";
import { toJsxRuntime } from "hast-util-to-jsx-runtime";
import type {
  ComponentPropsWithoutRef,
  ComponentPropsWithRef,
  ReactNode,
} from "react";
import { Fragment, jsx, jsxs } from "react/jsx-runtime";

import { parseMarkdownTree } from "../../lib/markdown/pipeline.ts";
import { CodeBlockCopyButton } from "./code-block-copy-button.tsx";
import { MarkdownCodeBlock } from "./markdown-code-block.tsx";
import { MarkdownColorPreview } from "./markdown-color-preview.tsx";
import { MarkdownFrame } from "./markdown-frame.tsx";
import { MarkdownTable } from "./markdown-table.tsx";
import { urlLabel } from "./url-label.tsx";

type MarkdownNodeProp = { node?: Element };

function omitNode<Props extends object>(props: Props): Omit<Props, "node"> {
  const cleanProps = { ...props };
  delete (cleanProps as Partial<MarkdownNodeProp>).node;
  return cleanProps;
}

function PreviewLinkRenderer({
  href,
  children,
  ...rest
}: ComponentPropsWithRef<"a"> & MarkdownNodeProp) {
  const address =
    typeof children === "string" && /^(?:https?:\/\/|www\.)/iu.test(children)
      ? children
      : undefined;
  const absolute = address?.startsWith("www.") ? `http://${address}` : address;
  const displaysDestination =
    absolute !== undefined &&
    (absolute === href ||
      (URL.canParse(absolute) && new URL(absolute).href === href));
  return (
    <a
      {...omitNode(rest)}
      href={href}
      target={href?.startsWith("#") ? "_self" : "_blank"}
      rel="noopener noreferrer"
    >
      {address && displaysDestination ? urlLabel(address) : children}
    </a>
  );
}

function PreviewSpanRenderer({
  children,
  ...rest
}: ComponentPropsWithoutRef<"span"> & MarkdownNodeProp) {
  const color = rest.node?.data?.colorPreview;
  if (typeof color === "string") {
    return <MarkdownColorPreview color={color} />;
  }
  return <span {...omitNode(rest)}>{children}</span>;
}

function PreviewMarkRenderer({
  children,
  ...rest
}: ComponentPropsWithoutRef<"mark"> & MarkdownNodeProp) {
  const templateVariable = rest.node?.data?.templateVariable;
  if (typeof templateVariable === "string") {
    return (
      <mark
        data-slot="template-variable"
        className="rounded-md bg-amber-100/90 px-1.5 py-0.5 font-medium text-amber-950 dark:bg-amber-500/20 dark:text-amber-200"
      >
        {templateVariable}
      </mark>
    );
  }
  return <mark {...omitNode(rest)}>{children}</mark>;
}

function PreviewDivRenderer({
  children,
  ...rest
}: ComponentPropsWithoutRef<"div"> & MarkdownNodeProp) {
  const copyCode = rest.node?.data?.copyCode;
  if (typeof copyCode === "string") {
    return <CodeBlockCopyButton code={copyCode} />;
  }
  return <div {...omitNode(rest)}>{children}</div>;
}

function PreviewPreRenderer(
  props: ComponentPropsWithoutRef<"pre"> & MarkdownNodeProp,
) {
  return <MarkdownCodeBlock {...omitNode(props)} />;
}

const PREVIEW_MARKDOWN_COMPONENTS = {
  table: MarkdownTable,
  pre: PreviewPreRenderer,
  a: PreviewLinkRenderer,
  span: PreviewSpanRenderer,
  mark: PreviewMarkRenderer,
  div: PreviewDivRenderer,
} as const;

export function OptionsPreviewMarkdown({
  source,
  className,
}: {
  readonly source: string;
  readonly className?: string;
}): ReactNode {
  const tree = parseMarkdownTree(source, {
    disableRawHtml: true,
    templateVariables: true,
  });
  return (
    <MarkdownFrame
      className={cn("text-[length:inherit]! leading-[inherit]!", className)}
    >
      {toJsxRuntime(tree, {
        Fragment,
        components: PREVIEW_MARKDOWN_COMPONENTS,
        ignoreInvalidStyle: true,
        jsx,
        jsxs,
        passKeys: true,
        passNode: true,
      })}
    </MarkdownFrame>
  );
}
