import { useTranslation } from "react-i18next";
import { useGet, useSet } from "ccstate-react";
import type { WorkflowComposerSignals } from "../signals/okou-page/tiptap-workflow-composer.ts";

export function PreviewEditor({
  composer,
}: {
  composer: WorkflowComposerSignals;
}) {
  const { t } = useTranslation();
  const mount = useSet(composer.setContainerRef$);
  const hasInput = useGet(composer.hasInput$);
  return (
    <main lang="en" className="mx-auto max-w-xl p-8">
      <h1>
        {t(($) => {
          return $.chat.composer.message;
        })}
      </h1>
      <div
        className="my-4 min-h-24 rounded-xl border p-4"
        data-filled={hasInput}
        ref={mount}
      />
      <label>
        {t(($) => {
          return $.artifacts.kinds.text;
        })}
        <textarea className="block w-full rounded-xl border p-4" />
      </label>
    </main>
  );
}
