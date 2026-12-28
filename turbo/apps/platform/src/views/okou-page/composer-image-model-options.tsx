import { isAutoSelectedModel } from "@okouai/core/auto-run-model";
import { useGet, useLastResolved, useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  effectiveImageModel$,
  findUserModel,
  userModels$,
} from "../../signals/external/user-models.ts";
import {
  composerImageModelDraft$,
  imageGenerationEnabled$,
  selectComposerImageModel$,
} from "../../signals/okou-page/composer-image-model.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { useMediaQuery } from "@okouai/ui";
import { ComposerImageSize } from "./composer-image-size.tsx";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { ImageModelPicker } from "./components/image-model-picker.tsx";

export function ComposerImageModelOptions({
  signals,
  showSize,
}: {
  readonly signals: ComposerSignals;
  readonly showSize: boolean;
}) {
  const { t } = useTranslation();
  const mobile = useMediaQuery("(width < 640px)") && showSize;
  const selected = useLastResolved(effectiveImageModel$);
  const modelSelection = useLastResolved(signals.model.modelSelection$);
  const models = useLastResolved(userModels$);
  const selectedModel = modelSelection?.selectedModel ?? null;
  const selectedModelEntry =
    selectedModel !== null && !isAutoSelectedModel(selectedModel)
      ? findUserModel(models, selectedModel)
      : undefined;
  const nativeFallback =
    selectedModelEntry?.provider === "codex" ||
    selectedModelEntry?.provider === "antigravity";
  const draft = useGet(composerImageModelDraft$);
  const enabled = useLoadable(imageGenerationEnabled$);
  const off = enabled.state === "hasData" && !enabled.data;
  const [change, selectModel] = useLoadableSet(selectComposerImageModel$);
  const signal = useGet(rootSignal$);
  return (
    <>
      <ImageModelPicker
        composer={{
          mobile,
          off,
          nativeFallback,
          onTurnOff: () => {
            detach(selectModel("off", off, signal), Reason.DomCallback);
          },
        }}
        preferred={draft ?? selected ?? null}
        label={t(($) => {
          return $.settings.paidTools.tools["image-generation"].name;
        })}
        disabled={
          enabled.state !== "hasData" || (change.state === "loading" && !draft)
        }
        upgrade={signals.imageModelUpgrade}
        onSelect={(model) => {
          detach(selectModel(model, off, signal), Reason.DomCallback);
        }}
      />
      {showSize && !off && (
        <ComposerImageSize create={signals.create} mobile={mobile} />
      )}
    </>
  );
}
