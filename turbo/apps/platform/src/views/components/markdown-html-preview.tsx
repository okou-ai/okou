import { useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { MarkdownHtmlPreviewSignals } from "../../signals/markdown-html-preview.ts";
import { MarkdownCodeBlock } from "./markdown-code-block.tsx";

export function MarkdownHtmlPreview({
  signals,
}: {
  readonly signals: MarkdownHtmlPreviewSignals;
}) {
  const { t } = useTranslation();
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
          <code>{signals.block.html}</code>
        </MarkdownCodeBlock>
      </div>
    );
  }
  return (
    <div
      data-markdown-ui
      className="my-4"
      data-html-preview-status={
        ready.state === "hasData" && ready.data ? "ready" : "loading"
      }
    >
      <iframe
        ref={setFrame}
        title={t(($) => {
          return $.shared.htmlPreview.label;
        })}
        sandbox={
          signals.block.surface === "chat"
            ? "allow-scripts"
            : "allow-scripts allow-popups allow-popups-to-escape-sandbox"
        }
        referrerPolicy="no-referrer"
        className="block w-full border-0"
      />
    </div>
  );
}
