import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  composerImageModelSelection$,
  composerImageToggle$,
  currentImageToolChange$,
  imageGenerationEnabled$,
  selectComposerImageModel$,
} from "../../signals/okou-page/composer-image-model.ts";
import type { ImageModelUpgradeDialogSignals } from "../../signals/okou-page/image-model-picker.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ImageModelPicker } from "./components/image-model-picker.tsx";

export function ComposerImageModelOptions({
  upgrade,
}: {
  readonly upgrade: ImageModelUpgradeDialogSignals;
}) {
  const { t } = useTranslation();
  const selected = useLastResolved(composerImageModelSelection$);
  const canToggle = useLastResolved(composerImageToggle$);
  const enabled = useLoadable(imageGenerationEnabled$);
  const off = enabled.state === "hasData" && !enabled.data;
  const change = useLoadable(currentImageToolChange$);
  const selectModel = useSet(selectComposerImageModel$);
  const signal = useGet(rootSignal$);
  return (
    <ImageModelPicker
      composer={{
        off,
        onTurnOff: canToggle
          ? () => {
              detach(selectModel("off", off, signal), Reason.DomCallback);
            }
          : undefined,
      }}
      preferred={selected ?? null}
      label={t(($) => {
        return $.settings.paidTools.tools["image-generation"].name;
      })}
      disabled={enabled.state !== "hasData" || change.state === "loading"}
      upgrade={upgrade}
      onSelect={(model) => {
        detach(selectModel(model, off, signal), Reason.DomCallback);
      }}
    />
  );
}
