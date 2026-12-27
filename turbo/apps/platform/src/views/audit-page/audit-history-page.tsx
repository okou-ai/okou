import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { Button, surfaceVariants } from "@okouai/ui";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  browserAuditFormatters$,
  displayAuditFormatters$,
  type AuditFormatters,
} from "../../signals/locale-formatters.ts";
import { hasActiveAuditFilters } from "../../signals/audit-page/audit-page-model.ts";
import {
  auditFilters$,
  auditPageNumber$,
  auditPage$,
  changeAuditFilters$,
  changeAuditPage$,
  refreshAuditHistory$,
  showAuditPermissions$,
  type AuditPageData,
} from "../../signals/audit-page/audit-page-signals.ts";
import { openSettingsBillingPlansDialog$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { authenticatedSessionKey$ } from "../../signals/auth.ts";
import { org$ } from "../../signals/org.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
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

function AuditPagination({ hasNext }: { readonly hasNext: boolean }) {
  const { t } = useTranslation();
  const page = useGet(auditPageNumber$);
  const change = useSet(changeAuditPage$);
  if (page === 1 && !hasNext) {
    return null;
  }
  return (
    <div className="flex items-center justify-center gap-3 pt-6">
      <Button
        type="button"
        variant="neutral"
        size="sm"
        disabled={page === 1}
        onClick={() => {
          change(page - 1);
        }}
      >
        {t(($) => {
          return $.auditHistory.previousPage;
        })}
      </Button>
      <span aria-current="page" className="text-sm tabular-nums">
        {page}
      </span>
      <Button
        type="button"
        variant="neutral"
        size="sm"
        disabled={!hasNext}
        onClick={() => {
          change(page + 1);
        }}
      >
        {t(($) => {
          return $.auditHistory.nextPage;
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
  preview,
  isError,
  filtered,
  formatters,
  onFilterByRun,
  onRetry,
  onClearFilters,
}: {
  readonly pageData: AuditPageData | null;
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
  const { events } = pageData;
  return (
    <>
      <AuditResourceView
        fadeBelow={preview !== null && events.length === 3}
        events={events}
        formatters={formatters}
        onFilterByRun={onFilterByRun}
      />
      {preview && <AuditUpgradeCard isAdmin={preview.isAdmin} />}
    </>
  );
}

/**
 * Settings > Audit Logs: identity checks and access changes, newest first.
 */
export function AuditHistorySection() {
  const session = useGet(authenticatedSessionKey$);
  const permissionsEnabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.AuditPermissions] ===
    true;
  const showPermissions = useGet(showAuditPermissions$);
  const permissions = permissionsEnabled && showPermissions;
  const filters = useGet(auditFilters$);
  const browserFormatters = useGet(browserAuditFormatters$);
  const displayFormatters = useLastResolved(displayAuditFormatters$);
  const formatters = displayFormatters ?? browserFormatters;
  const change = useSet(changeAuditFilters$);
  return (
    <div key={session} className="flex flex-col gap-6">
      <AuditToolbar
        onChange={change}
        permissionsEnabled={permissionsEnabled}
        filters={filters}
      />
      {permissions ? (
        <AuditPermissions formatters={formatters} />
      ) : (
        <Activity formatters={formatters} />
      )}
    </div>
  );
}

function Activity({ formatters }: { readonly formatters: AuditFormatters }) {
  const filters = useGet(auditFilters$);
  const currentLoadable = useLoadable(auditPage$);
  const org = useLastResolved(org$);
  const preview: AuditPreview | null =
    org?.tier === "limited-free-1" || org?.tier === "pro"
      ? { isAdmin: org.role === "admin" }
      : null;

  const retry = useSet(refreshAuditHistory$);
  const change = useSet(changeAuditFilters$);
  const pageData =
    currentLoadable.state === "hasData" ? currentLoadable.data : null;
  const isLoading = currentLoadable.state === "loading";
  const isError = currentLoadable.state === "hasError";

  return (
    <>
      <div aria-busy={isLoading}>
        <AuditHistoryBody
          pageData={pageData}
          preview={preview}
          isError={isError}
          filtered={hasActiveAuditFilters(filters)}
          formatters={formatters}
          onFilterByRun={(runId) => {
            change({ runId });
          }}
          onRetry={() => {
            retry();
          }}
          onClearFilters={() => {
            change("clear");
          }}
        />
      </div>
      {!preview && !isLoading && (
        <AuditPagination hasNext={Boolean(pageData?.nextCursor)} />
      )}
    </>
  );
}
