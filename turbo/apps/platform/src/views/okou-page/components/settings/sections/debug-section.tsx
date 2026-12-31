import { DEBUG_RUN_DURATIONS } from "@okouai/api-contracts/validators/user-preferences";
import { Button } from "@okouai/ui/components/ui/button";
import { useGet, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { TriangleAlert } from "lucide-react";
import { useTranslation } from "react-i18next";
import { displayExactDateTimeFormat$ } from "../../../../../signals/locale-formatters.ts";
import {
  updateUserPreference$,
  userPreferences$,
} from "../../../../../signals/okou-page/settings/user-preferences.ts";
import { SettingsGroup, SettingsRow } from "../settings-list.tsx";
import { pageSignal$ } from "../../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../../signals/utils.ts";
import { BuildInfoBlock } from "../build-info-block.tsx";
import { ConnectorCatalogReleaseBlock } from "../connector-catalog-release-block.tsx";
import { OpenrouterPresetSettings } from "../openrouter-preset-settings.tsx";
import { IndexedDbDiagnosticsBlock } from "../indexeddb-diagnostics-block.tsx";
import { WelcomeThreadCard } from "../welcome-thread-card.tsx";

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
    <SettingsRow
      setting="run-logs"
      below
      title={title}
      description={t(($) => {
        return $.settings.preferences.debug.runLogs.description;
      })}
      status={
        <div role="status" className="text-[13px] text-muted-foreground">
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
      extra={
        <p
          id={warningId}
          className="mt-3 flex items-start gap-2 rounded-surface-compact bg-amber-500/10 px-3 py-2.5 text-[13px] text-amber-800 dark:text-amber-200"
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
      }
    >
      <div
        role="group"
        aria-label={title}
        aria-describedby={warningId}
        className="flex flex-wrap gap-1.5"
      >
        {DEBUG_RUN_DURATIONS.map((duration) => {
          return (
            <Button
              key={duration}
              type="button"
              size="sm"
              variant="neutral"
              className="px-2.5 tabular-nums"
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
    </SettingsRow>
  );
}

export function DebugSection() {
  return (
    <div className="flex flex-col gap-8">
      <BuildInfoBlock />
      <ConnectorCatalogReleaseBlock />
      <SettingsGroup surfaceClassName="overflow-hidden">
        <OpenrouterPresetSettings />
        <WelcomeThreadCard />
        <DebugRunBlock />
        <IndexedDbDiagnosticsBlock />
      </SettingsGroup>
    </div>
  );
}
