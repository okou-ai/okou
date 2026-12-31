import {
  preventActivationOnSelection,
  startControlSelection,
} from "../../../components/selects-control-text.ts";
import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import { Button } from "@okouai/ui/components/ui/button";
import { Badge } from "@okouai/ui";
import { useGet, useLastResolved, useLoadableState } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ChevronDown, ChevronUp, Database } from "lucide-react";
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

  return (
    <summary
      onPointerDown={startControlSelection}
      onClick={preventActivationOnSelection}
      className="flex w-full cursor-default list-none items-start gap-4 p-4 text-left transition-colors hover:bg-state-hover [&::-webkit-details-marker]:hidden"
    >
      <span className="flex h-7 w-7 shrink-0 items-center justify-center">
        <Database size={22} className="text-muted-foreground" />
      </span>
      <span className="flex min-w-0 flex-1 flex-col gap-2">
        <span
          id="indexeddb-diagnostics-title"
          className="text-sm font-medium text-foreground"
        >
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.title;
          })}
        </span>
        <span className="text-sm text-muted-foreground">
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.description;
          })}
        </span>
        <span className="flex flex-wrap gap-1.5 font-mono text-[11px] text-foreground mac-window:select-text">
          <Badge>
            {t(($) => {
              return $.settings.preferences.debug.indexedDb.schema;
            })}
            : {diagnostics.version}
          </Badge>
          <Badge>
            {t(($) => {
              return $.settings.preferences.debug.indexedDb.stores;
            })}
            : {numberFormat.format(diagnostics.stores.length)}
          </Badge>
          <Badge>
            {t(($) => {
              return $.settings.preferences.debug.indexedDb.records;
            })}
            : {numberFormat.format(totalRecords(diagnostics))}
          </Badge>
        </span>
      </span>
      <ChevronDown className="mt-1 h-4 w-4 shrink-0 text-muted-foreground group-open:hidden" />
      <ChevronUp className="mt-1 hidden h-4 w-4 shrink-0 text-muted-foreground group-open:block" />
    </summary>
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
          <p className="text-xs leading-5 text-muted-foreground">
            {t(($) => {
              return $.settings.preferences.debug.indexedDb.snapshotDescription;
            })}
          </p>
        </div>
        <Button
          type="button"
          variant="outline"
          size="sm"
          className="h-8 px-2.5 text-xs"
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
          className="text-xs text-destructive mac-window:select-text"
        >
          {t(($) => {
            return $.settings.preferences.debug.indexedDb
              .measurementUnavailable;
          })}
        </p>
      )}
      {result === null && (
        <p role="status" className="text-xs text-muted-foreground">
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.snapshotEmpty;
          })}
        </p>
      )}
      {result && (
        <dl className="grid gap-3 rounded-md bg-muted/30 p-3 sm:grid-cols-3 mac-window:select-text">
          <div>
            <dt className="text-xs text-muted-foreground">
              {t(($) => {
                return $.settings.preferences.debug.indexedDb.snapshotThreads;
              })}
            </dt>
            <dd className="mt-1 font-mono text-sm text-foreground">
              {numberFormat.format(result.threadCount)}
            </dd>
          </div>
          <div>
            <dt className="text-xs text-muted-foreground">
              {t(($) => {
                return $.settings.preferences.debug.indexedDb.snapshotPayload;
              })}
            </dt>
            <dd className="mt-1 font-mono text-sm text-foreground">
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
            <dd className="mt-1 font-mono text-sm text-foreground">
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
    <div className="flex flex-col gap-4">
      <div className="flex flex-wrap items-start justify-between gap-3">
        <div className="max-w-2xl text-xs leading-5 text-muted-foreground">
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.countExplanation;
          })}
        </div>
      </div>
      {failed && (
        <p
          role="status"
          className="text-xs text-destructive mac-window:select-text"
        >
          {t(($) => {
            return $.settings.preferences.debug.indexedDb.unavailable;
          })}
        </p>
      )}
      <dl className="overflow-hidden rounded-md bg-muted/30 font-mono text-[11px] mac-window:select-text">
        {diagnostics.stores.map((store) => {
          return (
            <div
              key={store.name}
              className="flex items-center justify-between gap-4 border-b border-border/60 px-3 py-2.5 last:border-b-0"
            >
              <dt className="min-w-0 break-all text-foreground">
                {store.name}
              </dt>
              <dd className="shrink-0 text-muted-foreground">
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
      className="overflow-hidden rounded-xl bg-card border border-surface-border"
    >
      {diagnostics ? (
        <details className="group">
          <IndexedDbDiagnosticsSummary diagnostics={diagnostics} />
          <div className="border-t border-border/60 p-4">
            <IndexedDbDiagnosticsContent
              diagnostics={diagnostics}
              failed={loadableState === "hasError"}
            />
          </div>
        </details>
      ) : (
        <div className="flex items-start gap-4 p-4">
          <span className="flex h-7 w-7 shrink-0 items-center justify-center">
            <Database size={22} className="text-muted-foreground" />
          </span>
          <div className="flex min-w-0 flex-1 flex-col gap-3">
            <div
              id="indexeddb-diagnostics-title"
              className="text-sm font-medium text-foreground"
            >
              {t(($) => {
                return $.settings.preferences.debug.indexedDb.title;
              })}
            </div>
            <div className="flex flex-wrap items-center justify-between gap-3">
              <div className="text-sm text-muted-foreground">
                {loading ? (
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
                )}
              </div>
            </div>
          </div>
        </div>
      )}
    </section>
  );
}
