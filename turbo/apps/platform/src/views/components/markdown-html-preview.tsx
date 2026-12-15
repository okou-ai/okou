import { cn } from "@okouai/ui";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { MarkdownHtmlPreviewSignals } from "../../signals/markdown-html-preview.ts";
import { MarkdownCodeBlock } from "./markdown-code-block.tsx";

export function MarkdownHtmlPreview({
  signals,
}: {
  readonly signals: MarkdownHtmlPreviewSignals;
}) {
  const { t } = useTranslation();
  const block = useGet(signals.block$);
  const chatTheme = useGet(signals.chatTheme$);
  const ready = useLoadable(signals.ready$);
  const setFrame = useSet(signals.frameRef$);
  if (ready.state === "hasError") {
    return (
      <div data-markdown-ui data-html-preview-status="error">
        <p role="status" className="text-sm text-muted-foreground">
          {t(($) => {
            return $.shared.htmlPreview.loadError;
          })}
        </p>
        <MarkdownCodeBlock>
          <code>{block.html}</code>
        </MarkdownCodeBlock>
      </div>
    );
  }
  const pending = block.streaming && !(ready.state === "hasData" && ready.data);
  return (
    <div
      data-markdown-ui
      aria-busy={block.streaming}
      className={pending ? "my-4 animate-pulse rounded bg-muted/60" : "my-4"}
      data-html-preview-status={
        ready.state === "hasData" && ready.data ? "ready" : "loading"
      }
    >
      <iframe
        key={chatTheme}
        ref={setFrame}
        title={t(($) => {
          return $.shared.htmlPreview.label;
        })}
        sandbox={
          block.surface === "chat"
            ? "allow-scripts"
            : "allow-scripts allow-popups allow-popups-to-escape-sandbox"
        }
        referrerPolicy="no-referrer"
        height={block.surface === "chat" ? 96 : undefined}
        className={cn(
          "block w-full border-0",
          block.surface === "chat" &&
            "motion-safe:transition-[height] motion-safe:duration-200",
          block.streaming && "min-h-24 max-h-90",
        )}
      />
    </div>
  );
}
