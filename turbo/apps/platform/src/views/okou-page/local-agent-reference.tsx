import { useGet } from "ccstate-react";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { EditorDeviceChip } from "./device-reference.tsx";

export function EditorLocalAgentReferences({
  composer,
}: {
  readonly composer: ComposerSignals;
}) {
  const chips = useGet(composer.editor.agentChips$);
  return chips.map((chip) => {
    return <EditorDeviceChip key={chip.key} chip={chip} composer={composer} />;
  });
}
