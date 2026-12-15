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
import {
  ChevronRight,
  CircleAlert,
  ClipboardList,
  LoaderCircle,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import {
  browserAuditFormatters$,
  displayAuditFormatters$,
  type AuditFormatters,
} from "../../signals/locale-formatters.ts";
import {
  hasActiveAuditFilters,
  type AuditPageSize,
} from "../../signals/audit-page/audit-page-model.ts";
import {
  auditFilters$,
  auditPage$,
  auditSelectedEventId$,
  clearAllAuditFilters$,
  closeAuditEventDetail$,
  goToNextAuditPage$,
  goToPreviousAuditPage$,
  refreshAuditPage$,
  selectAuditEvent$,
  setAuditPageSize$,
  type AuditPageData,
} from "../../signals/audit-page/audit-page-signals.ts";
import { org$ } from "../../signals/org.ts";
import { openSettingsBillingPlansDialog$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { planTeamImg } from "../okou-page/platform-assets.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import { Link } from "../router/link.tsx";
import { AuditEventDetailPanel } from "./audit-event-detail.tsx";
import { PageLayout } from "../okou-page/sidebar-layout.tsx";
import { AuditPaginationFooter, runAuditCommand } from "./audit-shared.tsx";
import { AuditResourceView } from "./audit-resource-view.tsx";

const SKELETON_ROWS = [0, 1, 2, 3, 4, 5] as const;

function AuditPageHeader() {
  const { t } = useTranslation();
  return (
    <header className="hidden shrink-0 px-6 pt-10 md:block">
      <h1 className="mx-auto max-w-[1000px] text-lg font-semibold tracking-tight text-foreground">
        {t(($) => {
          return $.auditHistory.title;
        })}
      </h1>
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
  const Icon = kind === "error" ? CircleAlert : ClipboardList;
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
    <div className="flex min-h-0 flex-1 flex-col items-center justify-center gap-2.5 px-6 py-14 text-center">
      <span
        aria-hidden="true"
        className="mb-1 flex size-14 items-center justify-center rounded-2xl bg-gray-50 text-muted-foreground"
      >
        <Icon className="size-6" />
      </span>
      <h2 className="text-sm font-medium text-foreground">{title}</h2>
      {description && (
        <p className="max-w-72 text-sm text-muted-foreground">{description}</p>
      )}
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
            return $.auditHistory.states.showAll;
          })}
        </Button>
      ) : (
        <Link
          pathname={ROUTES.connectors}
          className={cn(
            buttonVariants({ variant: "neutral" }),
            "mt-2 no-underline",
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

function AuditStateSurface({
  kind,
  onRetry,
  onClearFilters,
}: {
  readonly kind: "loading" | "error" | "empty" | "no-results";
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
            <LoaderCircle
              className="size-3.5 animate-spin"
              aria-hidden="true"
            />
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
  preview,
  isError,
  filtered,
  selectedEventId,
  formatters,
  onSelectEvent,
  onRetry,
  onClearFilters,
}: {
  readonly pageData: AuditPageData | null;
  readonly preview: boolean;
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
      <AuditStateSurface
        kind="error"
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }
  if (pageData === null) {
    return (
      <AuditStateSurface
        kind="loading"
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }
  const firstEvent = pageData.events[0];
  if (!firstEvent) {
    return (
      <AuditStateSurface
        kind={filtered || pageData.pageIndex > 0 ? "no-results" : "empty"}
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }

  return (
    <AuditResourceView
      fadeBelow={preview && pageData.events.length === 3}
      events={pageData.events}
      formatters={formatters}
      activeRowId={selectedEventId}
      onSelectEvent={onSelectEvent}
    />
  );
}

function AuditUpgradeCard({ isAdmin }: { readonly isAdmin: boolean }) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const openPlans = useSet(openSettingsBillingPlansDialog$);
  return (
    <div className="@container mt-4">
      <div
        className={surfaceVariants({
          className: "flex flex-col gap-3 p-4 @lg:flex-row @lg:items-center",
        })}
      >
        <div className="flex min-w-0 flex-1 items-center gap-3">
          <img
            src={planTeamImg}
            alt=""
            width={56}
            height={56}
            className="size-14 shrink-0 object-contain"
          />
          <div>
            <h2 className="text-sm font-medium">
              {t(($) => {
                return $.auditHistory.upgrade.title;
              })}
            </h2>
            <p className="mt-0.5 text-sm text-muted-foreground">
              {t(($) => {
                return isAdmin
                  ? $.auditHistory.upgrade.description
                  : $.auditHistory.upgrade.memberHint;
              })}
            </p>
          </div>
        </div>
        {isAdmin && (
          <Button
            type="button"
            className="bg-foreground text-background hover:bg-foreground-hover active:bg-foreground-pressed"
            onClick={() => {
              runAuditCommand(openPlans("audit_upgrade", pageSignal));
            }}
          >
            {t(($) => {
              return $.auditHistory.upgrade.action;
            })}
          </Button>
        )}
      </div>
    </div>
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
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const filters = useGet(auditFilters$);
  const selectedEventId = useGet(auditSelectedEventId$);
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

  const isLoading = currentLoadable.state === "loading";
  const isError = settledLoadable.state === "hasError" && !isLoading;
  const pageData =
    settledLoadable.state === "hasData" ? settledLoadable.data : null;
  const selectedEvent = !isError
    ? (pageData?.events.find((item) => {
        return item.id === selectedEventId;
      }) ?? null)
    : null;

  const showAllEvents = () => {
    runAuditCommand(clearFilters(pageSignal));
  };
  const filtered = hasActiveAuditFilters(filters);
  const org = useLastResolved(org$);
  const preview = org?.tier === "limited-free-1" || org?.tier === "pro";
  const hasEvents = pageData !== null && pageData.events.length > 0;
  const showPinnedPagination = hasEvents && org?.tier === "team";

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
          />
        ),
      }}
    >
      <div className="flex min-h-0 flex-1 flex-col">
        <AuditPageHeader />

        <main className="flex min-h-0 flex-1 flex-col">
          <PageScrollArea
            testId="audit-scroll-viewport"
            busy={isLoading}
            className={
              showPinnedPagination
                ? "px-4 pb-5 pt-5 sm:px-6 md:pt-6"
                : "px-4 pb-safe-or-8 pt-5 sm:px-6 md:pt-6"
            }
          >
            <div className="mx-auto w-full min-w-0 max-w-[1000px]">
              {filtered && hasEvents && (
                <Button
                  type="button"
                  variant="quiet"
                  size="sm"
                  className="mb-3"
                  onClick={showAllEvents}
                >
                  {t(($) => {
                    return $.auditHistory.states.showAll;
                  })}
                </Button>
              )}
              <AuditPageBody
                preview={preview}
                pageData={pageData}
                isError={isError}
                filtered={filtered}
                selectedEventId={selectedEventId}
                formatters={formatters}
                onSelectEvent={selectEvent}
                onRetry={() => {
                  runAuditCommand(refresh(pageSignal));
                }}
                onClearFilters={showAllEvents}
              />
              {hasEvents && preview && (
                <AuditUpgradeCard isAdmin={org.role === "admin"} />
              )}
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
