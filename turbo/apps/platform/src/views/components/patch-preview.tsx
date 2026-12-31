import { useSet } from "ccstate-react";
import type { PatchPreviewSignals } from "../../signals/patch-preview.ts";
import { CodeBlockCopyButton } from "./code-block-copy-button.tsx";

export function PatchPreview({
  signals,
}: {
  readonly signals: PatchPreviewSignals;
}) {
  const containerRef = useSet(signals.containerRef$);
  return (
    <div
      data-panel={signals.panel || undefined}
      data-patch-preview
      data-markdown-ui
      className="relative min-w-0 text-xs"
    >
      {/* Pierre wraps lines but defaults its code viewport to overflow-x: scroll. */}
      <div
        ref={containerRef}
        data-patch-view
        className="[--diffs-font-size:0.75rem] [--diffs-line-height:1.25rem] [--diffs-overflow-override:auto] mac-window:select-text"
      />
      {!signals.panel && <CodeBlockCopyButton code={signals.patch} />}
    </div>
  );
}
