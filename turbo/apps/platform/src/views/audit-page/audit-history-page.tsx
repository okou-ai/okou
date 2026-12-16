import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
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
import { Loader2 } from "lucide-react";
import type { MouseEvent } from "react";
import { useTranslation } from "react-i18next";
import {
  browserAuditFormatters$,
  displayAuditFormatters$,
  type AuditFormatters,
} from "../../signals/locale-formatters.ts";
import {
  combineResourceOptions,
  hasActiveAuditFilters,
} from "../../signals/audit-page/audit-page-model.ts";
import {
  auditAppendedPage$,
  auditFilters$,
  auditLaterPageRequest$,
  auditObservedResources$,
  auditPage$,
  clearAllAuditFilters$,
  loadMoreAuditEvents$,
  mountAuditHistory$,
  retryAuditPage$,
  setAuditRunFilter$,
  showAuditPermissions$,
  type AuditPageData,
} from "../../signals/audit-page/audit-page-signals.ts";
import {
  closeSettingsModal$,
  openSettingsBillingPlansDialog$,
} from "../../signals/okou-page/settings/settings-dialog.ts";
import { org$ } from "../../signals/org.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { remoteDeviceDirectory$ } from "../../signals/remote-devices.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import { shouldHandleLinkClick } from "../router/link-click.ts";
import {
  emptySearchImg,
  noConnectorImg,
  planTeamImg,
} from "../okou-page/platform-assets.ts";
import { runAuditCommand } from "./audit-shared.tsx";
import { AuditResourceView } from "./audit-resource-view.tsx";
import { AuditPermissions } from "./audit-permissions.tsx";
import { AuditToolbar } from "./audit-toolbar.tsx";

const SKELETON_ROWS = [0, 1, 2, 3, 4, 5] as const;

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
                <Skeleton className="h-3 w-10" />
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}

function ViewConnectorsLink() {
  const { t } = useTranslation();
  const closeSettings = useSet(closeSettingsModal$);
  return (
    <Link
      pathname={ROUTES.connectors}
      onClick={(clickEvent: MouseEvent<HTMLAnchorElement>) => {
        if (shouldHandleLinkClick(clickEvent)) {
          closeSettings();
        }
      }}
      className={cn(
        buttonVariants({ variant: "neutral", size: "sm" }),
        "mt-4 no-underline",
      )}
    >
      {t(($) => {
        return $.auditHistory.states.viewConnectors;
      })}
    </Link>
  );
}

// The workflow and artifact list states: one surface holding the product's
// empty illustration, a title, one sentence and a small button. A failed read
// keeps the same footprint without the illustration, as the artifact library
// does, so a retry that lands either way does not move.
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
        ? t(($) => {
            return $.auditHistory.states.noResultsDescription;
          })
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
          src={kind === "no-results" ? emptySearchImg : noConnectorImg}
          alt=""
          className="mb-3 h-24 w-36 object-contain"
        />
      )}
      <h3 className="text-sm font-medium text-foreground">{title}</h3>
      <p className="mt-1 max-w-md text-sm text-muted-foreground">
        {description}
      </p>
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
        <ViewConnectorsLink />
      )}
    </div>
  );
}

// The artifact library's paging control: one neutral button under the list
// that turns into a retry when a later page fails.
function AuditLoadMore({ hasMore }: { readonly hasMore: boolean }) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const request = useLoadable(auditLaterPageRequest$);
  const state =
    request.state === "loading"
      ? "loading"
      : request.state === "hasError"
        ? "error"
        : "idle";
  const loadMore = useSet(loadMoreAuditEvents$);
  if (!hasMore) {
    return null;
  }
  return (
    <div className="flex justify-center pt-6">
      <Button
        type="button"
        variant="neutral"
        disabled={state === "loading"}
        onClick={() => {
          runAuditCommand(loadMore(pageSignal));
        }}
      >
        {state === "loading" && (
          <Loader2 className="size-4 animate-spin" aria-hidden="true" />
        )}
        {state === "error"
          ? t(($) => {
              return $.auditHistory.states.tryAgain;
            })
          : t(($) => {
              return $.auditHistory.loadMore;
            })}
      </Button>
    </div>
  );
}

// Plans below Team see only the three newest events; the card says so and,
// for an admin, opens the plan chooser.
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
            <h3 className="text-sm font-medium">
              {t(($) => {
                return $.auditHistory.upgrade.title;
              })}
            </h3>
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

interface AuditPreview {
  readonly isAdmin: boolean;
}

function AuditHistoryBody({
  pageData,
  appended,
  preview,
  isError,
  filtered,
  formatters,
  onFilterByRun,
  onRetry,
  onClearFilters,
}: {
  readonly pageData: AuditPageData | null;
  readonly appended: AuditPageData | null;
  readonly preview: AuditPreview | null;
  readonly isError: boolean;
  readonly filtered: boolean;
  readonly formatters: AuditFormatters;
  readonly onFilterByRun: (runId: string) => void;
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
  if (pageData.events.length === 0) {
    return (
      <AuditStateMessage
        kind={filtered ? "no-results" : "empty"}
        onRetry={onRetry}
        onClearFilters={onClearFilters}
      />
    );
  }
  const events = appended
    ? [...pageData.events, ...appended.events]
    : pageData.events;
  return (
    <>
      <AuditResourceView
        fadeBelow={preview !== null && events.length === 3}
        events={events}
        formatters={formatters}
        onFilterByRun={onFilterByRun}
      />
      <AuditLoadMore hasMore={(appended ?? pageData).nextCursor !== null} />
      {preview && <AuditUpgradeCard isAdmin={preview.isAdmin} />}
    </>
  );
}

/**
 * Settings > Access history: what a member allowed Okou to reach -- connector
 * permissions, accounts and devices -- newest first, a day at a time.
 */
export function AuditHistorySection() {
  const pageSignal = useGet(pageSignal$);
  const mount = useSet(mountAuditHistory$);
  const permissionsEnabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.AuditPermissions] ===
    true;
  const showPermissions = useGet(showAuditPermissions$);
  const permissions = permissionsEnabled && showPermissions;
  const filters = useGet(auditFilters$);
  const observedResources = useGet(auditObservedResources$);
  const devicesLoadable = useLastLoadable(remoteDeviceDirectory$);
  const browserFormatters = useGet(browserAuditFormatters$);
  const displayFormatters = useLastResolved(displayAuditFormatters$);
  const formatters = displayFormatters ?? browserFormatters;
  const currentLoadable = useLoadable(auditPage$);
  const appended = useGet(auditAppendedPage$);
  const org = useLastResolved(org$);
  const preview: AuditPreview | null =
    org?.tier === "limited-free-1" || org?.tier === "pro"
      ? { isAdmin: org.role === "admin" }
      : null;

  const retry = useSet(retryAuditPage$);
  const clearFilters = useSet(clearAllAuditFilters$);
  const setRunFilter = useSet(setAuditRunFilter$);

  const resourceOptions = combineResourceOptions(
    observedResources,
    devicesLoadable.state === "hasData" ? devicesLoadable.data : [],
    filters.type,
  );
  const isLoading = currentLoadable.state === "loading";
  const isError = currentLoadable.state === "hasError";
  const pageData =
    currentLoadable.state === "hasData" ? currentLoadable.data : null;

  return (
    <div ref={mount} className="flex flex-col gap-6">
      <AuditToolbar
        permissionsEnabled={permissionsEnabled}
        filters={filters}
        resourceOptions={resourceOptions}
      />
      {permissions ? (
        <AuditPermissions formatters={formatters} />
      ) : (
        <div aria-busy={isLoading}>
          <AuditHistoryBody
            pageData={pageData}
            appended={appended}
            preview={preview}
            isError={isError}
            filtered={hasActiveAuditFilters(filters)}
            formatters={formatters}
            onFilterByRun={(runId) => {
              runAuditCommand(setRunFilter(runId, pageSignal));
            }}
            onRetry={() => {
              runAuditCommand(retry(pageSignal));
            }}
            onClearFilters={() => {
              runAuditCommand(clearFilters(pageSignal));
            }}
          />
        </div>
      )}
    </div>
  );
}
