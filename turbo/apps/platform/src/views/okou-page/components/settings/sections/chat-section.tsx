import { ToggleButton } from "@okouai/ui";
import { useGet, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Cpu, ImageIcon } from "lucide-react";
import { useTranslation } from "react-i18next";

import { userModels$ } from "../../../../../signals/external/user-models.ts";
import {
  imagePreviewMode$,
  setImagePreviewMode$,
  type ImagePreviewMode,
} from "../../../../../signals/image-preview-mode.ts";
import { resolveModelFirstStoredUserSelection } from "../../../../../signals/okou-page/model-default-selection.ts";
import { updateDefaultModelPreference$ } from "../../../../../signals/okou-page/settings/default-model-preference.ts";
import { rootSignal$ } from "../../../../../signals/root-signal.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import {
  ModelProviderPicker,
  useExplicitModelSelectionChange,
} from "../../model-provider-picker.tsx";
import { PreferenceCardRow } from "../preference-card-row.tsx";
import { SendModePreference } from "../send-mode-preference.tsx";

function DefaultModelPreference() {
  const { t } = useTranslation();
  const models = useLastResolved(userModels$);
  const { select: handleChange, selecting: mutating } =
    useExplicitModelSelectionChange({
      setModelSelection$: updateDefaultModelPreference$,
    });
  const current = resolveModelFirstStoredUserSelection(models);

  return (
    <PreferenceCardRow
      icon={Cpu}
      title={t(($) => {
        return $.settings.preferences.chat.defaultModel.title;
      })}
      description={t(($) => {
        return $.settings.preferences.chat.defaultModel.description;
      })}
    >
      <ModelProviderPicker
        value={current}
        onChange={handleChange}
        triggerClassName="h-9 w-full sm:w-[260px]"
        disabled={models === undefined || mutating}
      />
    </PreferenceCardRow>
  );
}

const PREVIEW_MODES: readonly ImagePreviewMode[] = ["dialog", "sidebar"];

function ImagePreviewPreference() {
  const { t } = useTranslation();
  const current = useGet(imagePreviewMode$);
  const [save, setMode] = useLoadableSet(setImagePreviewMode$);
  const rootSignal = useGet(rootSignal$);
  if (current === null) {
    return null;
  }

  const title = t(($) => {
    return $.settings.preferences.chat.imagePreview.title;
  });
  return (
    <PreferenceCardRow
      icon={ImageIcon}
      title={title}
      description={t(($) => {
        return $.settings.preferences.chat.imagePreview.description;
      })}
    >
      <div
        role="group"
        aria-label={title}
        className="flex flex-wrap gap-2 shrink-0"
      >
        {PREVIEW_MODES.map((mode) => {
          return (
            <ToggleButton
              key={mode}
              type="button"
              selected={current === mode}
              disabled={save.state === "loading"}
              onClick={() => {
                if (current !== mode) {
                  detach(setMode(mode, rootSignal), Reason.DomCallback);
                }
              }}
            >
              {mode === "dialog"
                ? t(($) => {
                    return $.settings.preferences.chat.imagePreview.dialog;
                  })
                : t(($) => {
                    return $.settings.preferences.chat.imagePreview.sidebar;
                  })}
            </ToggleButton>
          );
        })}
      </div>
    </PreferenceCardRow>
  );
}

export function ChatSection() {
  return (
    <section className="flex flex-col gap-3">
      <DefaultModelPreference />
      <SendModePreference />
      <ImagePreviewPreference />
    </section>
  );
}
