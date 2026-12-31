import { useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";

import type {
  MermaidDiagramImage,
  MermaidDiagramSignals,
} from "../../signals/mermaid-diagram.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { CodeBlockCopyButton } from "./code-block-copy-button.tsx";
import { MarkdownCodeBlock } from "./markdown-code-block.tsx";

function MermaidCodeBlock({ signals }: { signals: MermaidDiagramSignals }) {
  return (
    <MarkdownCodeBlock>
      <code>{signals.code}</code>
      <CodeBlockCopyButton code={signals.code} />
    </MarkdownCodeBlock>
  );
}

function DiagramImage({ image }: { image: MermaidDiagramImage }) {
  const { t } = useTranslation();
  const setImageRef = useSet(image.imageRef$);
  return (
    <img
      ref={setImageRef}
      alt={t(($) => {
        return $.shared.mermaid.diagramLabel;
      })}
      // An absolutely positioned <img> whose width and height are `auto`
      // is laid out at its own intrinsic size, so the inset alone leaves
      // the diagram at lightbox scale and `object-fit` has nothing to fit
      // into. The size is therefore stated: `calc` rather than `100%`,
      // since a percentage resolves against the padding box, which the
      // box's own padding would not clear.
      //
      // github-markdown-css paints every image on an opaque canvas
      // colour from an unlayered rule, which a utility cannot outrank, so
      // the transparent fill has to be important.
      className="absolute inset-2 w-[calc(100%-16px)] h-[calc(100%-16px)] object-contain bg-transparent!"
    />
  );
}

/**
 * Renders a ```mermaid fenced block from signals prepared ahead of render.
 *
 * A fence has exactly two presentations: a rendered diagram when the mermaid
 * parser accepted the source, and an ordinary code block when it did not.
 */
export function MermaidDiagramView({
  signals,
}: {
  signals: MermaidDiagramSignals;
}) {
  const { t } = useTranslation();
  const openPreview = useSet(signals.openPreview$);
  const viewSignal = useViewSignal();
  const { image } = signals;

  if (image === null) {
    return <MermaidCodeBlock signals={signals} />;
  }

  return (
    <div className="mb-4" data-mermaid-status="rendered">
      <button
        type="button"
        // `border-[1px]` names the width on purpose: this edge is a 1px
        // line, and the shared `border` hairline token is 0.5px.
        className="relative block w-full max-w-[420px] aspect-4/3 my-1 p-2 border-[1px] border-[hsl(var(--foreground)/0.1)] rounded-lg bg-[hsl(var(--muted)/0.3)] overflow-hidden cursor-zoom-in"
        aria-label={t(($) => {
          return $.shared.mermaid.expand;
        })}
        data-slot="mermaid-diagram-trigger"
        onClick={(event) => {
          // File metadata lets each preview surface present the diagram as
          // diagram.svg with download support.
          openPreview(image.file, event.currentTarget, viewSignal);
        }}
      >
        <DiagramImage image={image} />
      </button>
      {signals.showSource && (
        <details data-slot="mermaid-diagram-source">
          <summary className="cursor-default text-muted-foreground text-[0.8125rem]">
            {t(($) => {
              return $.shared.mermaid.viewSource;
            })}
          </summary>
          {/* The Markdown adapter gives every `pre` a 14px block margin from an
              unlayered rule, so the tighter gap under the summary has to be
              important rather than merely more specific. */}
          <MarkdownCodeBlock className="mt-2!">
            <code>{signals.code}</code>
          </MarkdownCodeBlock>
        </details>
      )}
    </div>
  );
}
