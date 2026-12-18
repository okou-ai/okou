import { Field } from "@base-ui/react/field";
import { DEBUG_RUN_DURATIONS } from "@okouai/api-contracts/validators/user-preferences";
import { Button } from "@okouai/ui/components/ui/button";
import { Switch } from "@okouai/ui/components/ui/switch";
import { useGet, useLastResolved, useLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Bug, TriangleAlert } from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  captureNetworkBodiesRemaining$,
  updateCaptureNetworkBodies$,
} from "../../../../../signals/okou-page/settings/debug-network-capture.ts";
import { displayExactDateTimeFormat$ } from "../../../../../signals/locale-formatters.ts";
import {
  updateUserPreference$,
  userPreferences$,
} from "../../../../../signals/okou-page/settings/user-preferences.ts";
import { PreferenceCardRow } from "../preference-card-row.tsx";
import { pageSignal$ } from "../../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { BuildInfoBlock } from "../build-info-block.tsx";
import { ConnectorCatalogReleaseBlock } from "../connector-catalog-release-block.tsx";
import { OpenrouterPresetSettings } from "../openrouter-preset-settings.tsx";
import { IndexedDbDiagnosticsBlock } from "../indexeddb-diagnostics-block.tsx";
import { WelcomeThreadCard } from "../welcome-thread-card.tsx";

const CAPTURE_RUN_COUNT = 3;

function DebugRunBlock() {
  const { t } = useTranslation();
  const warningId = "debug-run-privacy-warning";
  const preferences = useLastResolved(userPreferences$);
  const format = useLastResolved(displayExactDateTimeFormat$);
  const [save, update] = useLoadableSet(updateUserPreference$);
  const signal = useGet(pageSignal$);
  const until = preferences?.debugRunUntil;
  const title = t(($) => {
    return $.settings.preferences.debug.runLogs.title;
  });

  return (
    <div className="overflow-hidden rounded-xl border border-surface-border bg-card">
      <PreferenceCardRow
        grouped
        icon={Bug}
        title={title}
        description={t(($) => {
          return $.settings.preferences.debug.runLogs.description;
        })}
        status={
          <div role="status" className="text-sm text-muted-foreground">
            {until && format ? (
              <time dateTime={until}>
                {t(
                  ($) => {
                    return $.settings.preferences.debug.runLogs.deadline;
                  },
                  { time: format.format(new Date(until)) },
                )}
              </time>
            ) : null}
          </div>
        }
      >
        <div
          role="group"
          aria-label={title}
          aria-describedby={warningId}
          className="flex flex-wrap gap-1"
        >
          {DEBUG_RUN_DURATIONS.map((duration) => {
            return (
              <Button
                key={duration}
                type="button"
                size="xs"
                variant="neutral"
                disabled={!preferences || save.state === "loading"}
                onClick={() => {
                  detach(
                    update({ debugRunDuration: duration }, signal),
                    Reason.DomCallback,
                  );
                }}
              >
                {duration}
              </Button>
            );
          })}
        </div>
      </PreferenceCardRow>
      <p
        id={warningId}
        className="flex items-start gap-2 border-t border-surface-border bg-amber-500/10 px-4 py-3 text-sm text-amber-800 dark:text-amber-200"
      >
        <TriangleAlert
          aria-hidden="true"
          size={16}
          className="mt-0.5 shrink-0"
        />
        {t(($) => {
          return $.settings.preferences.debug.runLogs.warning;
        })}
      </p>
    </div>
  );
}

function CaptureNetworkBodiesBlock() {
  const { t } = useTranslation();
  const remainingLoadable = useLoadable(captureNetworkBodiesRemaining$);
  const remaining =
    remainingLoadable.state === "hasData" ? remainingLoadable.data : 0;
  const [captureLoadable, updateCapture] = useLoadableSet(
    updateCaptureNetworkBodies$,
  );
  const saving = captureLoadable.state === "loading";
  const pageSignal = useGet(pageSignal$);
  const enabled = remaining > 0;

  const handleToggle = (checked: boolean) => {
    detach(
      updateCapture(checked ? CAPTURE_RUN_COUNT : 0, pageSignal),
      Reason.DomCallback,
    );
  };

  return (
    <div className="flex flex-col gap-3">
      <Field.Root className="flex items-center gap-4 bg-card p-4 rounded-xl border border-surface-border">
        <div className="shrink-0">
          <div className="flex h-7 w-7 items-center justify-center">
            <Bug size={22} className="text-muted-foreground" />
          </div>
        </div>
        <div className="flex flex-1 flex-col gap-1 min-w-0">
          <Field.Label className="text-sm font-medium text-foreground">
            {t(($) => {
              return $.settings.preferences.debug.capture.title;
            })}
          </Field.Label>
          <Field.Description className="text-sm text-muted-foreground">
            {enabled
              ? t(
                  ($) => {
                    return $.settings.preferences.debug.capture.enabled;
                  },
                  {
                    count: remaining,
                  },
                )
              : t(($) => {
                  return $.settings.preferences.debug.capture.disabled;
                })}
          </Field.Description>
        </div>
        <Switch
          checked={enabled}
          onCheckedChange={handleToggle}
          disabled={saving}
        />
      </Field.Root>
    </div>
  );
}

export function DebugSection() {
  return (
    <div className="flex flex-col gap-6">
      <BuildInfoBlock />
      <ConnectorCatalogReleaseBlock />
      <OpenrouterPresetSettings />
      <WelcomeThreadCard />
      <IndexedDbDiagnosticsBlock />
      <DebugRunBlock />
      <CaptureNetworkBodiesBlock />
    </div>
  );
}
