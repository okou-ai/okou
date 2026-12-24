import { useGet, useSet } from "ccstate-react";
import { mountPatchPreview$ } from "../../signals/patch-preview.ts";
import { theme$ } from "../../signals/theme.ts";
import { CodeBlockCopyButton } from "./code-block-copy-button.tsx";

export function PatchPreview({
  patch,
  panel = false,
}: {
  readonly patch: string;
  readonly panel?: boolean;
}) {
  const mount = useSet(mountPatchPreview$);
  const theme = useGet(theme$);
  return (
    <div
      key={theme + patch}
      ref={mount}
      data-panel={panel || undefined}
      data-patch-preview
      data-markdown-ui
      className="relative min-w-0 text-xs"
    >
      {/* Pierre wraps lines but defaults its code viewport to overflow-x: scroll. */}
      <div
        data-patch-view
        className="[--diffs-font-size:0.75rem] [--diffs-line-height:1.25rem] [--diffs-overflow-override:auto]"
      />
      <pre className="m-0! p-3 whitespace-pre-wrap! wrap-anywhere!">
        {patch}
      </pre>
      {!panel && <CodeBlockCopyButton code={patch} />}
    </div>
  );
}
