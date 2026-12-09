import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { Button, Skeleton, surfaceVariants, useMediaQuery } from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import {
  ChevronRight,
  CircleAlert,
  ClipboardList,
  LockKeyhole,
  RefreshCw,
  Search,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  browserAuditFormatters$,
  displayAuditFormatters$,
  type AuditFormatters,
} from "../../signals/locale-formatters.ts";
import {
  combineResourceOptions,
  hasActiveAuditFilters,
  isSplitLayoutType,
  type AuditPageSize,
} from "../../signals/audit-page/audit-page-model.ts";
import {
  auditDetailDismissed$,
  auditFilters$,
  auditObservedResources$,
  auditPage$,
  auditSelectedEventId$,
  clearAllAuditFilters$,
  closeAuditEventDetail$,
  goToNextAuditPage$,
  goToPreviousAuditPage$,
  refreshAuditPage$,
  selectAuditEvent$,
  setAuditPageSize$,
  setAuditRunFilter$,
  type AuditPageData,
} from "../../signals/audit-page/audit-page-signals.ts";
import { org$ } from "../../signals/org.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { Link } from "../router/link.tsx";
import { AuditDetailSheet } from "./audit-event-detail.tsx";
import { AuditJourneyView } from "./audit-journey-view.tsx";
import { AuditPaginationFooter, runAuditCommand } from "./audit-shared.tsx";
import { AuditSplitView } from "./audit-split-view.tsx";
import { AuditToolbar } from "./audit-toolbar.tsx";

const DESKTOP_SPLIT_MEDIA_QUERY = "(min-width: 1024px)";
const SKELETON_ROWS = [0, 1, 2, 3, 4, 5] as const;

function ScopeIndicator({ orgName }: { readonly orgName: string | undefined }) {
  const { t } = useTranslation();
  return (
    <div className="inline-flex items-center gap-1.5 text-xs text-muted-foreground">
      <LockKeyhole className="size-3.5 shrink-0" aria-hidden="true" />
      {orgName ? (
        <span>
          {t(
            ($) => {
              return $.auditHistory.scope.inWorkspace;
            },
            { workspace: orgName },
          )}
        </span>
      ) : (
        <span>
          {t(($) => {
            return $.auditHistory.scope.currentWorkspace;
          })}
        </span>
      )}
    </div>
  );
}

function AuditPageHeader({
  orgName,
}: {
  readonly orgName: string | undefined;
}) {
  const { t } = useTranslation();
  return (
    <header className="shrink-0 bg-transparent px-4 pb-0 pt-4 sm:px-6 md:pt-10">
      <div className="mx-auto flex w-full max-w-[1000px] items-start justify-between gap-4">
        <div className="min-w-0">
          <h1 className="hidden text-lg font-semibold tracking-tight text-foreground md:block">
            {t(($) => {
              return $.auditHistory.title;
            })}
          </h1>
          <p className="text-sm text-muted-foreground md:mt-0.5">
            {t(($) => {
              return $.auditHistory.description;
            })}
          </p>
        </div>
        <div className="hidden shrink-0 pt-1 md:block">
          <ScopeIndicator orgName={orgName} />
        </div>
      </div>
    </header>
  );
}

function AuditStateMessageBody({
  kind,
  onRetry,
  onClearFilters,
}: {
  readonly kind: "error" | "empty" | "no-results";
  readonly onRetry: () => void;
  readonly onClearFilters: () => void;
}) {
  const { t } = useTranslation();
  const Icon =
    kind === "error"
      ? CircleAlert
      : kind === "no-results"
        ? Search
        : ClipboardList;
  const title =
    kind === "error"
      ? t(($) => {
          return $.auditHistory.states.errorTitle;
        })
      : kind === "no-results"
        ? t(($) => {
            return $.auditHistory.states.noResultsTitle;
          })
        : t(($) => {
            return $.auditHistory.states.emptyTitle;
          });
  const description =
    kind === "error"
      ? t(($) => {
          return $.auditHistory.states.errorDescription;
        })
      : kind === "no-results"
        ? t(($) => {
            return $.auditHistory.states.noResultsDescription;
          })
        : t(($) => {
            return $.auditHistory.states.emptyDescription;
          });

  return (
    <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-2.5 px-6 py-14 text-center">
      <span
        aria-hidden="true"
        className="mb-1 flex size-14 items-center justify-center rounded-2xl bg-gray-50 text-muted-foreground"
      >
        <Icon className="size-6" />
      </span>
      <h2 className="text-sm font-medium text-foreground">{title}</h2>
      <p className="max-w-72 text-sm text-muted-foreground">{description}</p>
      {kind === "error" ? (
        <Button
          type="button"
          variant="neutral"
          className="mt-2"
          onClick={onRetry}
        >
          {t(($) => {
            return $.auditHistory.states.tryAgain;
          })}
        </Button>
      ) : kind === "no-results" ? (
        <Button
          type="button"
          variant="neutral"
          className="mt-2"
          onClick={onClearFilters}
        >
          {t(($) => {
            return $.auditHistory.states.clearFilters;
          })}
        </Button>
      ) : (
        <Button
          variant="neutral"
          className="mt-2"
          nativeButton={false}
          render={
            <Link pathname={ROUTES.connectors} className="no-underline" />
          }
        >
          {t(($) => {
            return $.auditHistory.states.viewConnectors;
          })}
        </Button>
      )}
    </div>
  );
}

function AuditStateSurface({
  kind,
  zoneLabel,
  onRetry,
  onClearFilters,
}: {
  readonly kind: "loading" | "error" | "empty" | "no-results";
  readonly zoneLabel: string;
  readonly onRetry: () => void;
  readonly onClearFilters: () => void;
}) {
  const { t } = useTranslation();

  return (
    <div
      className={surfaceVariants({
        className: "flex min-h-[420px] flex-col overflow-clip",
      })}
    >
      <div className="flex items-center justify-between border-b border-divider/50 px-5 py-4 text-xs text-muted-foreground">
        <span>
          {kind === "loading"
            ? t(($) => {
                return $.auditHistory.states.loadingHeader;
              })
            : t(($) => {
                return $.auditHistory.title;
              })}
        </span>
        <span>{zoneLabel}</span>
      </div>

      {kind === "loading" ? (
        <div className="min-h-0 flex-1 overflow-hidden">
          {SKELETON_ROWS.map((index) => {
            return (
              <div
                key={index}
                className="flex items-center gap-3 border-b border-divider/40 px-5 py-4 last:border-b-0"
              >
                <Skeleton className="size-8 rounded-lg" />
                <div className="flex-1 space-y-2">
                  <Skeleton className="h-3 w-48" />
                  <Skeleton className="h-3 w-32" />
                </div>
                <Skeleton className="h-3 w-16" />
              </div>
            );
          })}
        </div>
      ) : (
        <AuditStateMessageBody
          kind={kind}
          onRetry={onRetry}
          onClearFilters={onClearFilters}
        />
      )}

      <footer className="flex h-14 shrink-0 items-center justify-between border-t border-divider/50 px-5 text-xs text-muted-foreground">
        <span className="inline-flex items-center gap-2">
          {kind === "loading" && (
            <RefreshCw className="size-3.5 animate-spin" aria-hidden="true" />
          )}
          {kind === "loading"
            ? t(($) => {
                return $.auditHistory.states.loadingFooter;
              })
            : kind === "error"
              ? t(($) => {
                  return $.auditHistory.states.errorFooter;
                })
              : t(($) => {
                  return $.auditHistory.states.emptyFooter;
                })}
        </span>
        <Button type="button" variant="quiet" size="sm" disabled>
          {t(($) => {
            return $.auditHistory.pagination.next;
          })}
          <ChevronRight className="size-3.5" aria-hidden="true" />
        </Button>
      </footer>
    </div>
  );
}

function AuditPageBody({
  pageData,
  splitMode,
  isDesktop,
  isError,
  isLoading,
  filtered,
  selectedEventId,
  detailDismissed,
  formatters,
  onSelectEvent,
  onCloseDetail,
  onFilterByRun,
  onRetry,
  onClearFilters,
  onPrevious,
  onNext,
  onPageSizeChange,
}: {
  readonly pageData: AuditPageData | null;
  readonly splitMode: boolean;
  readonly isDesktop: boolean;
  readonly isError: boolean;
  readonly isLoading: boolean;
  readonly filtered: boolean;
  readonly selectedEventId: string | null;
  readonly detailDismissed: boolean;
  readonly formatters: AuditFormatters;
  readonly onSelectEvent: (eventId: string) => void;
  readonly onCloseDetail: () => void;
  readonly onFilterByRun: (runId: string) => void;
  readonly onRetry: () => void;
  readonly onClearFilters: () => void;
  readonly onPrevious: () => void;
  readonly onNext: (cursor: string) => void;
  readonly onPageSizeChange: (size: AuditPageSize) => void;
}) {
  if (isError) {
    return (
      <AuditStateSurface
        kind="error"
        zoneLabel={formatters.zoneLabel}
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }
  if (pageData === null) {
    return (
      <AuditStateSurface
        kind="loading"
        zoneLabel={formatters.zoneLabel}
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }
  if (pageData.events.length === 0) {
    return (
      <AuditStateSurface
        kind={filtered || pageData.pageIndex > 0 ? "no-results" : "empty"}
        zoneLabel={formatters.zoneLabel}
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }

  const explicitSelected: AuditEvent | null =
    selectedEventId === null
      ? null
      : (pageData.events.find((item) => {
          return item.id === selectedEventId;
        }) ?? null);

  if (splitMode) {
    const inlineSelectedEvent =
      isDesktop && !detailDismissed
        ? (explicitSelected ?? pageData.events[0] ?? null)
        : null;
    return (
      <AuditSplitView
        events={pageData.events}
        formatters={formatters}
        inlineSelectedEvent={inlineSelectedEvent}
        activeRowId={
          isDesktop
            ? (inlineSelectedEvent?.id ?? null)
            : (explicitSelected?.id ?? null)
        }
        pageIndex={pageData.pageIndex}
        limit={pageData.limit}
        hasNext={pageData.nextCursor !== null}
        loading={isLoading}
        onSelectEvent={onSelectEvent}
        onCloseDetail={onCloseDetail}
        onFilterByRun={onFilterByRun}
        onPrevious={onPrevious}
        onNext={() => {
          if (pageData.nextCursor !== null) {
            onNext(pageData.nextCursor);
          }
        }}
        onPageSizeChange={onPageSizeChange}
      />
    );
  }

  return (
    <AuditJourneyView
      events={pageData.events}
      formatters={formatters}
      selectedEventId={explicitSelected?.id ?? null}
      onSelectEvent={onSelectEvent}
    />
  );
}

function PinnedJourneyPagination({
  pageData,
  loading,
  onPrevious,
  onNext,
  onPageSizeChange,
}: {
  readonly pageData: AuditPageData;
  readonly loading: boolean;
  readonly onPrevious: () => void;
  readonly onNext: (cursor: string) => void;
  readonly onPageSizeChange: (size: AuditPageSize) => void;
}) {
  return (
    <div className="shrink-0 border-t border-divider/50 bg-background px-4 sm:px-6">
      <div className="mx-auto w-full max-w-[1000px]">
        <AuditPaginationFooter
          pageIndex={pageData.pageIndex}
          limit={pageData.limit}
          count={pageData.events.length}
          hasNext={pageData.nextCursor !== null}
          loading={loading}
          compact
          bordered={false}
          className="bg-transparent px-1"
          onPrevious={onPrevious}
          onNext={() => {
            if (pageData.nextCursor !== null) {
              onNext(pageData.nextCursor);
            }
          }}
          onPageSizeChange={onPageSizeChange}
        />
      </div>
    </div>
  );
}

export function AuditHistoryPage() {
  const pageSignal = useGet(pageSignal$);
  const filters = useGet(auditFilters$);
  const selectedEventId = useGet(auditSelectedEventId$);
  const detailDismissed = useGet(auditDetailDismissed$);
  const observedResources = useGet(auditObservedResources$);
  const devicesLoadable = useLastLoadable(remoteDeviceDirectory$);
  const org = useLastResolved(org$);
  const browserFormatters = useGet(browserAuditFormatters$);
  const displayFormatters = useLastResolved(displayAuditFormatters$);
  const formatters = displayFormatters ?? browserFormatters;
  const currentLoadable = useLoadable(auditPage$);
  const settledLoadable = useLastLoadable(auditPage$);
  const isDesktop = useMediaQuery(DESKTOP_SPLIT_MEDIA_QUERY);

  const selectEvent = useSet(selectAuditEvent$);
  const closeDetail = useSet(closeAuditEventDetail$);
  const refresh = useSet(refreshAuditPage$);
  const clearFilters = useSet(clearAllAuditFilters$);
  const previousPage = useSet(goToPreviousAuditPage$);
  const nextPage = useSet(goToNextAuditPage$);
  const setPageSize = useSet(setAuditPageSize$);
  const setRunFilter = useSet(setAuditRunFilter$);

  const resourceOptions = combineResourceOptions(
    observedResources,
    devicesLoadable.state === "hasData" ? devicesLoadable.data : [],
    filters.type,
  );
  const isLoading = currentLoadable.state === "loading";
  const isError = settledLoadable.state === "hasError" && !isLoading;
  const pageData =
    settledLoadable.state === "hasData" ? settledLoadable.data : null;
  const splitMode = isSplitLayoutType(filters.type);
  const sheetEvent =
    !splitMode || !isDesktop
      ? (pageData?.events.find((item) => {
          return item.id === selectedEventId;
        }) ?? null)
      : null;

  const handleFilterByRun = (runId: string) => {
    runAuditCommand(setRunFilter(runId, pageSignal));
  };

  const showPinnedJourneyPagination =
    !splitMode && !isError && pageData !== null && pageData.events.length > 0;

  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <AuditPageHeader orgName={org?.name} />

      <main className="flex min-h-0 flex-1 flex-col">
        <AuditToolbar
          filters={filters}
          resourceOptions={resourceOptions}
          loading={isLoading}
        />
        <PageScrollArea
          testId="audit-scroll-viewport"
          busy={isLoading}
          className={
            showPinnedJourneyPagination
              ? "px-4 pb-5 pt-5 sm:px-6 md:pt-6"
              : "px-4 pb-safe-or-8 pt-5 sm:px-6 md:pt-6"
          }
        >
          <div className="mx-auto w-full min-w-0 max-w-[1000px]">
            <AuditPageBody
              pageData={pageData}
              splitMode={splitMode}
              isDesktop={isDesktop}
              isError={isError}
              isLoading={isLoading}
              filtered={hasActiveAuditFilters(filters)}
              selectedEventId={selectedEventId}
              detailDismissed={detailDismissed}
              formatters={formatters}
              onSelectEvent={selectEvent}
              onCloseDetail={closeDetail}
              onFilterByRun={handleFilterByRun}
              onRetry={() => {
                runAuditCommand(refresh(pageSignal));
              }}
              onClearFilters={() => {
                runAuditCommand(clearFilters(pageSignal));
              }}
              onPrevious={() => {
                runAuditCommand(previousPage(pageSignal));
              }}
              onNext={(cursor) => {
                runAuditCommand(nextPage(cursor, pageSignal));
              }}
              onPageSizeChange={(size) => {
                runAuditCommand(setPageSize(size, pageSignal));
              }}
            />
          </div>
        </PageScrollArea>
        {showPinnedJourneyPagination && (
          <PinnedJourneyPagination
            pageData={pageData}
            loading={isLoading}
            onPrevious={() => {
              runAuditCommand(previousPage(pageSignal));
            }}
            onNext={(cursor) => {
              runAuditCommand(nextPage(cursor, pageSignal));
            }}
            onPageSizeChange={(size) => {
              runAuditCommand(setPageSize(size, pageSignal));
            }}
          />
        )}
      </main>

      <div className="shrink-0 border-t border-divider/50 bg-background px-4 py-2.5 md:hidden">
        <ScopeIndicator orgName={org?.name} />
      </div>

      <AuditDetailSheet
        event={sheetEvent}
        formatters={formatters}
        onClose={closeDetail}
        onFilterByRun={handleFilterByRun}
      />
    </div>
  );
}
