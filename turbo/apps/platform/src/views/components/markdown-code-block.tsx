import { useSet } from "ccstate-react";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { saveAttachmentBlob$ } from "../../signals/attachment-lifetime.ts";
import { desktopMenu } from "../okou-page/desktop-menu.ts";
import type { ComponentPropsWithoutRef } from "react";
import { MarkdownHorizontalScroll } from "./markdown-horizontal-scroll.tsx";

/**
 * A Markdown code block. The vendored sheet made `pre > code` the scroller;
 * the code now scrolls inside `MarkdownHorizontalScroll`, which also ends that
 * selector's match, so `code` is inline and the 16px inset moves onto the
 * scroll content. The scroll parts are `span`s (`phrasing`), because `pre`
 * admits phrasing content only.
 *
 * The copy button arrives as the last child and stays in the scroll content,
 * but its `absolute` box is placed against the positioned scroll-area root.
 * That root is an ancestor of the scrolling viewport, so the viewport neither
 * scrolls nor clips the button: it keeps the block's corner while the code
 * scrolls, and `pre:hover` still reveals it.
 */
function codeExtension(language: string) {
  const extensions: Record<string, string> = {
    typescript: "ts",
    javascript: "js",
    python: "py",
    rust: "rs",
    bash: "sh",
    shell: "sh",
    ruby: "rb",
    csharp: "cs",
    markdown: "md",
    yaml: "yaml",
    plaintext: "txt",
  };
  return extensions[language] ?? (language || "txt");
}

export function MarkdownCodeBlock({
  children,
  ...props
}: ComponentPropsWithoutRef<"pre">) {
  const signal = useViewSignal();
  const save = useSet(saveAttachmentBlob$);
  return (
    <pre
      {...props}
      onContextMenu={(event) => {
        props.onContextMenu?.(event);
        const button =
          event.currentTarget.querySelector<HTMLButtonElement>(
            "button[data-code]",
          );
        const code = button?.dataset.code;
        if (!button || !code) {
          return;
        }
        const language =
          event.currentTarget
            .querySelector("code")
            ?.className.match(/\blanguage-([a-z0-9]+)\b/i)?.[1]
            ?.toLowerCase() ?? "";
        desktopMenu(
          event,
          [
            {
              copyCode: (choice) => {
                return choice.deliver?.(code);
              },
              saveCode: () => {
                save(
                  new Blob([code], { type: "text/plain" }),
                  "code." + codeExtension(language),
                );
              },
            },
          ],
          signal,
        );
      }}
    >
      <MarkdownHorizontalScroll
        phrasing
        className="relative rounded-[inherit]"
        contentClassName="p-4"
      >
        {children}
      </MarkdownHorizontalScroll>
    </pre>
  );
}
