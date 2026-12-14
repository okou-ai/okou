import {
  Button,
  buttonVariants,
  cn,
  Skeleton,
  surfaceVariants,
} from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  browserAuditFormatters$,
  displayAuditFormatters$,
  type AuditFormatters,
} from "../../signals/locale-formatters.ts";
import {
  combineResourceOptions,
  hasActiveAuditFilters,
  type AuditPageSize,
} from "../../signals/audit-page/audit-page-model.ts";
import {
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
import { pageSignal$ } from "../../signals/page-signal.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { Link } from "../router/link.tsx";
import { AuditEventDetailPanel } from "./audit-event-detail.tsx";
import { emptySearchImg, emptyUsageImg } from "../okou-page/platform-assets.ts";
import { PageLayout } from "../okou-page/sidebar-layout.tsx";
import { AuditPaginationFooter, runAuditCommand } from "./audit-shared.tsx";
import { AuditResourceView } from "./audit-resource-view.tsx";
import { AuditToolbar } from "./audit-toolbar.tsx";

const SKELETON_ROWS = [0, 1, 2, 3, 4, 5] as const;

// The connectors and artifacts title block: title over one sentence, both
// hidden on a phone, where the top bar carries the page name.
function AuditPageHeader() {
  const { t } = useTranslation();
  return (
    <header className="hidden shrink-0 px-4 pt-10 sm:px-6 md:block">
      <div className="mx-auto w-full max-w-[900px]">
        <h1 className="text-lg font-semibold tracking-tight text-foreground">
          {t(($) => {
            return $.auditHistory.title;
          })}
        </h1>
        <p className="mt-0.5 text-sm text-muted-foreground">
          {t(($) => {
            return $.auditHistory.description;
          })}
        </p>
      </div>
    </header>
  );
}

// The artifacts list skeleton: a day heading over the inset rows it stands for.
function AuditLoadingState() {
  const { t } = useTranslation();
  return (
    <div
      role="status"
      aria-label={t(($) => {
        return $.auditHistory.states.loading;
      })}
    >
      <div className="mb-3 flex h-5 items-center">
        <Skeleton className="h-3.5 w-20" />
      </div>
      <div className={surfaceVariants({ className: "overflow-hidden p-2" })}>
        {SKELETON_ROWS.map((index) => {
          return (
            <div key={index}>
              {index > 0 ? <div className="mx-3 h-px bg-divider/50" /> : null}
              <div className="flex items-center gap-3 px-3 py-3">
                <Skeleton className="size-8 shrink-0 rounded-lg" />
                <div className="flex min-w-0 flex-1 flex-col gap-2">
                  <Skeleton className="h-3.5 w-2/5" />
                  <Skeleton className="h-3 w-1/4" />
                </div>
                <Skeleton className="h-3 w-14" />
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}

// The workflow and artifact list states: one page surface holding the
// product's empty illustration, a title, one sentence and a small button. A
// failed read keeps the same footprint without the illustration, as the
// artifact library does, so a retry that lands either way does not move.
function AuditStateMessage({
  kind,
  onRetry,
  onClearFilters,
}: {
  readonly kind: "error" | "empty" | "no-results";
  readonly onRetry: () => void;
  readonly onClearFilters: () => void;
}) {
  const { t } = useTranslation();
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
        ? null
        : t(($) => {
            return $.auditHistory.states.emptyDescription;
          });

  return (
    <div
      role={kind === "error" ? "alert" : "status"}
      className={surfaceVariants({
        className:
          "flex min-h-[20rem] flex-col items-center justify-center px-6 text-center",
      })}
    >
      {kind !== "error" && (
        <img
          src={kind === "no-results" ? emptySearchImg : emptyUsageImg}
          alt=""
          className="mb-3 h-24 w-36 object-contain"
        />
      )}
      <h2 className="text-sm font-medium text-foreground">{title}</h2>
      {description && (
        <p className="mt-1 max-w-md text-sm text-muted-foreground">
          {description}
        </p>
      )}
      {kind === "error" ? (
        <Button
          type="button"
          variant="neutral"
          size="sm"
          className="mt-4"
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
          size="sm"
          className="mt-4"
          onClick={onClearFilters}
        >
          {t(($) => {
            return $.auditHistory.states.clearFilters;
          })}
        </Button>
      ) : (
        <Link
          pathname={ROUTES.connectors}
          className={cn(
            buttonVariants({ variant: "neutral", size: "sm" }),
            "mt-4 no-underline",
          )}
        >
          {t(($) => {
            return $.auditHistory.states.viewConnectors;
          })}
        </Link>
      )}
    </div>
  );
}

function AuditPageBody({
  pageData,
  isError,
  filtered,
  selectedEventId,
  formatters,
  onSelectEvent,
  onRetry,
  onClearFilters,
}: {
  readonly pageData: AuditPageData | null;
  readonly isError: boolean;
  readonly filtered: boolean;
  readonly selectedEventId: string | null;
  readonly formatters: AuditFormatters;
  readonly onSelectEvent: (eventId: string, trigger: HTMLElement) => void;
  readonly onRetry: () => void;
  readonly onClearFilters: () => void;
}) {
  if (isError) {
    return (
      <AuditStateMessage
        kind="error"
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }
  if (pageData === null) {
    return <AuditLoadingState />;
  }
  const firstEvent = pageData.events[0];
  if (!firstEvent) {
    return (
      <AuditStateMessage
        kind={filtered || pageData.pageIndex > 0 ? "no-results" : "empty"}
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }

  return (
    <AuditResourceView
      events={pageData.events}
      formatters={formatters}
      activeRowId={selectedEventId}
      onSelectEvent={onSelectEvent}
    />
  );
}

function PinnedPagination({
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
    <div className="shrink-0 border-t border-divider/50 px-4 sm:px-6">
      <div className="mx-auto w-full max-w-[900px]">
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
  const observedResources = useGet(auditObservedResources$);
  const devicesLoadable = useLastLoadable(remoteDeviceDirectory$);
  const browserFormatters = useGet(browserAuditFormatters$);
  const displayFormatters = useLastResolved(displayAuditFormatters$);
  const formatters = displayFormatters ?? browserFormatters;
  const currentLoadable = useLoadable(auditPage$);
  const settledLoadable = useLastLoadable(auditPage$);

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
  const selectedEvent = !isError
    ? (pageData?.events.find((item) => {
        return item.id === selectedEventId;
      }) ?? null)
    : null;

  const handleFilterByRun = (runId: string) => {
    runAuditCommand(setRunFilter(runId, pageSignal));
  };

  const showPinnedPagination =
    !isError && pageData !== null && pageData.events.length > 0;

  return (
    <PageLayout
      rightSidebar={{
        open: selectedEvent !== null,
        widthKey: "audit",
        content: selectedEvent && (
          <AuditEventDetailPanel
            event={selectedEvent}
            formatters={formatters}
            onClose={closeDetail}
            onFilterByRun={handleFilterByRun}
          />
        ),
      }}
    >
      <div className="flex min-h-0 flex-1 flex-col">
        <AuditPageHeader />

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
              showPinnedPagination
                ? "px-4 pb-5 pt-6 sm:px-6"
                : "px-4 pb-safe-or-8 pt-6 sm:px-6"
            }
          >
            <div className="mx-auto w-full min-w-0 max-w-[900px]">
              <AuditPageBody
                pageData={pageData}
                isError={isError}
                filtered={hasActiveAuditFilters(filters)}
                selectedEventId={selectedEventId}
                formatters={formatters}
                onSelectEvent={selectEvent}
                onRetry={() => {
                  runAuditCommand(refresh(pageSignal));
                }}
                onClearFilters={() => {
                  runAuditCommand(clearFilters(pageSignal));
                }}
              />
            </div>
          </PageScrollArea>
          {showPinnedPagination && (
            <PinnedPagination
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
      </div>
    </PageLayout>
  );
}
