import { cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import type { MarkdownHtmlPreviewSignals } from "../../signals/markdown-html-preview.ts";
import { isAbortError } from "../../signals/utils.ts";
import { MarkdownCodeBlock } from "./markdown-code-block.tsx";

export function MarkdownHtmlPreview({
  signals,
}: {
  readonly signals: MarkdownHtmlPreviewSignals;
}) {
  const { t } = useTranslation();
  const block = useGet(signals.block$);
  const chatTheme = useGet(signals.chatTheme$);
  const layout = useGet(signals.layout$);
  const [painting, paint] = useLoadableSet(signals.paint$);
  const setFrame = signals.frameRefFor(useSet(signals.frameRef$), paint);
  // Incomplete streamed markup can be invalid. Keep the last frame until
  // the final revision either renders or falls back to its original source.
  if (
    layout === "failed" ||
    (!block.streaming &&
      painting.state === "hasError" &&
      !isAbortError(painting.error))
  ) {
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
  const isReady = layout === "ready";
  const pending = block.streaming && !isReady;
  return (
    <div
      data-markdown-ui
      aria-busy={block.streaming}
      className={
        pending
          ? "my-4 motion-safe:animate-skeleton-pulse rounded-lg bg-skeleton"
          : "my-4"
      }
      data-html-preview-status={isReady ? "ready" : "loading"}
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
          block.streaming && "min-h-24 max-h-90",
          block.streaming &&
            isReady &&
            "motion-safe:transition-[height] motion-safe:duration-200",
        )}
      />
    </div>
  );
}
