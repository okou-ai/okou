import {
  selectsControlText,
  startControlSelection,
} from "../../../components/selects-control-text.ts";
import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import { Button } from "@okouai/ui/components/ui/button";
import { Collapsible } from "@base-ui/react/collapsible";
import { useGet, useLastResolved, useLoadableState } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ChevronDown } from "lucide-react";
import { useTranslation } from "react-i18next";

import {
  indexedDbDiagnostics$,
  measureIndexedDbSnapshot$,
} from "../../../../signals/chat-database/signals.ts";
import type { IndexedDbDiagnostics } from "../../../../signals/external/idb-diagnostics-store.ts";
import {
  millisecondFormat$,
  numberFormat$,
  oneDecimalFormat$,
  ungroupedNumberFormat$,
} from "../../../../signals/locale-formatters.ts";
import { pageSignal$ } from "../../../../signals/page-signal.ts";
import { detach, Reason } from "../../../../signals/utils.ts";
import { cn, listRowDividerClassName } from "@okouai/ui";
import { SettingLanding } from "./setting-landing.tsx";
import { SettingsRow } from "./settings-list.tsx";

interface SizeFormats {
  readonly ungrouped: Intl.NumberFormat;
  readonly oneDecimal: Intl.NumberFormat;
}

function formatSize(bytes: number, formats: SizeFormats): string {
  if (bytes < 1024) {
    return `${formats.ungrouped.format(bytes)}B`;
  }
  if (bytes < 1024 * 1024) {
    return `${formats.oneDecimal.format(bytes / 1024)}KB`;
  }
  return `${formats.oneDecimal.format(bytes / (1024 * 1024))}MB`;
}

function totalRecords(diagnostics: IndexedDbDiagnostics): number {
  return diagnostics.stores.reduce((total, store) => {
    return total + store.recordCount;
  }, 0);
}

function IndexedDbDiagnosticsSummary({
  diagnostics,
}: {
  readonly diagnostics: IndexedDbDiagnostics;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);

  const facts = [
    {
      label: t(($) => {
        return $.settings.preferences.debug.indexedDb.schema;
      }),
      value: diagnostics.version,
    },
    {
      label: t(($) => {
        return $.settings.preferences.debug.indexedDb.stores;
      }),
      value: numberFormat.format(diagnostics.stores.length),
    },
    {
      label: t(($) => {
        return $.settings.preferences.debug.indexedDb.records;
      }),
      value: numberFormat.format(totalRecords(diagnostics)),
    },
  ];

  return (
    <Collapsible.Trigger
      onPointerDown={startControlSelection}
      onClick={(event) => {
        // A drag across the counts selects them instead of folding the row.
        if (selectsControlText(event)) {
          event.preventBaseUIHandler();
        }
      }}
      className="group -mx-5 flex w-[calc(100%+--spacing(10))] cursor-default items-center gap-6 px-5 py-3.5 text-left outline-none transition-colors hover:bg-state-hover focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
    >
      <span className="flex min-w-0 flex-1 flex-col gap-0.5">
        <span
          id="indexeddb-diagnostics-title"
          className="text-sm font-medium text-foreground"
        >
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.title;
          })}
        </span>
        <span className="text-[13px] text-muted-foreground">
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.description;
          })}
        </span>
        <span className="flex flex-wrap gap-x-3 text-[13px] text-muted-foreground tabular-nums mac-window:select-text">
          {facts.map(({ label, value }) => {
            return (
              <span key={label}>
                {label}: <span className="text-foreground">{value}</span>
              </span>
            );
          })}
        </span>
      </span>
      <ChevronDown
        aria-hidden="true"
        className="size-4 shrink-0 text-muted-foreground group-data-panel-open:rotate-180 motion-safe:transition-transform motion-safe:duration-200 motion-safe:ease-out"
      />
    </Collapsible.Trigger>
  );
}

function SnapshotMeasurement() {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const numberFormat = useGet(numberFormat$);
  const ungroupedNumberFormat = useGet(ungroupedNumberFormat$);
  const oneDecimalFormat = useGet(oneDecimalFormat$);
  const millisecondFormat = useGet(millisecondFormat$);
  const [measurement, measure] = useLoadableSet(measureIndexedDbSnapshot$);
  const loading = measurement.state === "loading";
  const result = measurement.state === "hasData" ? measurement.data : undefined;

  return (
    <section
      aria-labelledby="indexeddb-snapshot-title"
      className="flex flex-col gap-3"
    >
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="flex min-w-0 flex-1 flex-col gap-1">
          <h3
            id="indexeddb-snapshot-title"
            className="text-sm font-medium text-foreground"
          >
            {t(($) => {
              return $.settings.preferences.debug.indexedDb.snapshotTitle;
            })}
          </h3>
          <p className="max-w-prose text-[13px] text-muted-foreground">
            {t(($) => {
              return $.settings.preferences.debug.indexedDb.snapshotDescription;
            })}
          </p>
        </div>
        <Button
          type="button"
          variant="neutral"
          size="sm"
          disabled={loading}
          onClick={() => {
            detach(measure(pageSignal), Reason.DomCallback);
          }}
        >
          {loading
            ? t(($) => {
                return $.settings.preferences.debug.indexedDb.measuring;
              })
            : t(($) => {
                return $.settings.preferences.debug.indexedDb.measureSnapshot;
              })}
        </Button>
      </div>
      {measurement.state === "hasError" && (
        <p
          role="status"
          className="text-[13px] text-destructive mac-window:select-text"
        >
          {t(($) => {
            return $.settings.preferences.debug.indexedDb
              .measurementUnavailable;
          })}
        </p>
      )}
      {result === null && (
        <p role="status" className="text-[13px] text-muted-foreground">
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.snapshotEmpty;
          })}
        </p>
      )}
      {result && (
        <dl className="grid gap-3 rounded-surface-compact bg-muted/40 p-3 sm:grid-cols-3 mac-window:select-text">
          <div>
            <dt className="text-xs text-muted-foreground">
              {t(($) => {
                return $.settings.preferences.debug.indexedDb.snapshotThreads;
              })}
            </dt>
            <dd className="mt-0.5 text-sm font-medium text-foreground tabular-nums">
              {numberFormat.format(result.threadCount)}
            </dd>
          </div>
          <div>
            <dt className="text-xs text-muted-foreground">
              {t(($) => {
                return $.settings.preferences.debug.indexedDb.snapshotPayload;
              })}
            </dt>
            <dd className="mt-0.5 text-sm font-medium text-foreground tabular-nums">
              {formatSize(result.payloadBytes, {
                ungrouped: ungroupedNumberFormat,
                oneDecimal: oneDecimalFormat,
              })}
            </dd>
          </div>
          <div>
            <dt className="text-xs text-muted-foreground">
              {t(($) => {
                return $.settings.preferences.debug.indexedDb
                  .snapshotReadDuration;
              })}
            </dt>
            <dd className="mt-0.5 text-sm font-medium text-foreground tabular-nums">
              {millisecondFormat.format(result.readDurationMs)}
            </dd>
          </div>
        </dl>
      )}
    </section>
  );
}

function IndexedDbDiagnosticsContent({
  diagnostics,
  failed,
}: {
  readonly diagnostics: IndexedDbDiagnostics;
  readonly failed: boolean;
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);

  return (
    <div className="flex flex-col gap-4 pb-4">
      <p className="max-w-prose text-[13px] text-muted-foreground">
        {t(($) => {
          return $.settings.preferences.debug.indexedDb.countExplanation;
        })}
      </p>
      {failed && (
        <p
          role="status"
          className="text-[13px] text-destructive mac-window:select-text"
        >
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.unavailable;
          })}
        </p>
      )}
      <dl className="rounded-surface-compact bg-muted/40 px-3 text-xs mac-window:select-text">
        {diagnostics.stores.map((store) => {
          return (
            <div
              key={store.name}
              className="flex items-center justify-between gap-4 border-t border-t-divider py-2 first:border-t-0"
            >
              <dt className="min-w-0 font-mono break-all text-foreground">
                {store.name}
              </dt>
              <dd className="shrink-0 text-muted-foreground tabular-nums">
                {numberFormat.format(store.recordCount)}
              </dd>
            </div>
          );
        })}
      </dl>
      <SnapshotMeasurement />
    </div>
  );
}

export function IndexedDbDiagnosticsBlock() {
  const { t } = useTranslation();
  const diagnostics = useLastResolved(indexedDbDiagnostics$);
  const loadableState = useLoadableState(indexedDbDiagnostics$);
  const loading = loadableState === "loading";

  return (
    <section
      aria-labelledby="indexeddb-diagnostics-title"
      tabIndex={-1}
      className={cn(listRowDividerClassName, "relative outline-none")}
    >
      {diagnostics ? (
        <Collapsible.Root>
          <IndexedDbDiagnosticsSummary diagnostics={diagnostics} />
          <Collapsible.Panel
            keepMounted
            className="h-[var(--collapsible-panel-height)] overflow-hidden data-ending-style:h-0 data-starting-style:h-0 motion-safe:transition-[height] motion-safe:duration-200 motion-safe:ease-out"
          >
            <IndexedDbDiagnosticsContent
              diagnostics={diagnostics}
              failed={loadableState === "hasError"}
            />
          </Collapsible.Panel>
        </Collapsible.Root>
      ) : (
        <SettingsRow
          titleId="indexeddb-diagnostics-title"
          title={t(($) => {
            return $.settings.preferences.debug.indexedDb.title;
          })}
          description={
            loading ? (
              <LoadingSkeleton
                variant="text"
                label={t(($) => {
                  return $.settings.preferences.debug.indexedDb.loading;
                })}
              />
            ) : (
              t(($) => {
                return $.settings.preferences.debug.indexedDb.unavailable;
              })
            )
          }
        />
      )}
      <SettingLanding id="indexed-db" />
    </section>
  );
}
