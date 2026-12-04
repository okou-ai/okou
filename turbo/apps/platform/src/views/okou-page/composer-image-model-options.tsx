import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { effectiveImageModel$ } from "../../signals/external/user-model-preference.ts";
import {
  pendingComposerImageModelSave$,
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
  const selected = useLastResolved(effectiveImageModel$);
  const pending = useGet(pendingComposerImageModelSave$);
  const selectModel = useSet(selectComposerImageModel$);
  const signal = useGet(rootSignal$);
  return (
    <ImageModelPicker
      composer
      preferred={pending?.model ?? selected ?? null}
      label={t(($) => {
        return $.settings.paidTools.tools["image-generation"].name;
      })}
      disabled={pending !== null}
      upgrade={upgrade}
      onSelect={(model) => {
        detach(selectModel(model, signal), Reason.DomCallback);
      }}
    />
  );
}
