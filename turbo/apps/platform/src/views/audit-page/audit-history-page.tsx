import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { Button, surfaceVariants } from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLastResolved,
  useLoadable,
  useSet,
} from "ccstate-react";
import { Loader2 } from "lucide-react";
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
import { openSettingsBillingPlansDialog$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { org$ } from "../../signals/org.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { remoteDeviceInventory$ } from "../../signals/remote-devices.ts";
import {
  emptySearchImg,
  noConnectorImg,
  planTeamImg,
} from "../okou-page/platform-assets.ts";
import {
  AuditRowsSkeleton,
  AuditStateSurface,
  runAuditCommand,
  ViewConnectorsLink,
} from "./audit-shared.tsx";
import { AuditResourceView } from "./audit-resource-view.tsx";
import { AuditPermissions } from "./audit-permissions.tsx";
import { AuditToolbar } from "./audit-toolbar.tsx";

// The activity tab's copy for the shared state surface.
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
    <AuditStateSurface
      role={kind === "error" ? "alert" : "status"}
      image={
        kind === "error"
          ? undefined
          : kind === "no-results"
            ? emptySearchImg
            : noConnectorImg
      }
      title={title}
      description={description}
    >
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
    </AuditStateSurface>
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
  const { t } = useTranslation();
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
    return (
      <AuditRowsSkeleton
        label={t(($) => {
          return $.auditHistory.states.loading;
        })}
      />
    );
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
 * Settings > Audit Logs: identity checks and access changes, newest first.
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
  const devicesLoadable = useLastLoadable(remoteDeviceInventory$);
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
