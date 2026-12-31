import { SegmentControl, SegmentControlItem } from "@okouai/ui";
import { useGet, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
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
import { SendModePreference } from "../send-mode-preference.tsx";
import { SettingsGroup, SettingsRow } from "../settings-list.tsx";

function DefaultModelPreference() {
  const { t } = useTranslation();
  const models = useLastResolved(userModels$);
  const { select: handleChange, selecting: mutating } =
    useExplicitModelSelectionChange({
      setModelSelection$: updateDefaultModelPreference$,
    });
  const current = resolveModelFirstStoredUserSelection(models);

  return (
    <SettingsRow
      setting="default-model"
      below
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
        triggerClassName="h-8 w-auto max-w-full"
        disabled={models === undefined || mutating}
      />
    </SettingsRow>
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
    <SettingsRow
      setting="image-preview"
      below
      title={title}
      description={t(($) => {
        return $.settings.preferences.chat.imagePreview.description;
      })}
    >
      <SegmentControl
        indicator
        size="sm"
        aria-label={title}
        value={current}
        disabled={save.state === "loading"}
        onValueChange={(mode: ImagePreviewMode) => {
          detach(setMode(mode, rootSignal), Reason.DomCallback);
        }}
      >
        {PREVIEW_MODES.map((mode) => {
          return (
            <SegmentControlItem key={mode} value={mode}>
              {mode === "dialog"
                ? t(($) => {
                    return $.settings.preferences.chat.imagePreview.dialog;
                  })
                : t(($) => {
                    return $.settings.preferences.chat.imagePreview.sidebar;
                  })}
            </SegmentControlItem>
          );
        })}
      </SegmentControl>
    </SettingsRow>
  );
}

export function ChatSection() {
  return (
    <SettingsGroup>
      <DefaultModelPreference />
      <SendModePreference />
      <ImagePreviewPreference />
    </SettingsGroup>
  );
}
