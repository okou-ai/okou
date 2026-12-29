import { Collapsible } from "@base-ui/react/collapsible";
import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { buttonVariants, cn, CopyButton } from "@okouai/ui";
import { useSet } from "ccstate-react";
import { ArrowUpRight, ChevronDown } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { closeSettingsModal$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import {
  formatShortId,
  isDeletedCustomConnector,
} from "../../signals/audit-page/audit-page-model.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import {
  selectsControlText,
  startControlSelection,
} from "../components/selects-control-text.ts";
import { deviceLink } from "../okou-page/remote-device-directory.tsx";
import { Link } from "../router/link.tsx";
import type { AuditEventPresentation } from "./audit-event-row.tsx";
import { auditPermissionActionText } from "./audit-labels.ts";
import { AuditActor } from "./audit-shared.tsx";

// The facts and the folded technical rows share one label column, so their
// values start on the same line.
const DETAIL_GRID_CLASS =
  "grid grid-cols-[6rem_minmax(0,1fr)] gap-x-4 gap-y-2 sm:grid-cols-[7.5rem_minmax(0,1fr)]";

function DetailRow({
  label,
  children,
}: {
  readonly label: string;
  readonly children: ReactNode;
}) {
  return (
    <>
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="min-w-0 break-words text-foreground">{children}</dd>
    </>
  );
}

function CopyableIdValue({
  value,
  copyLabel,
}: {
  readonly value: string;
  readonly copyLabel: string;
}) {
  return (
    <span className="inline-flex items-center gap-1 font-mono tabular-nums mac-window:max-w-full">
      <span className="mac-window:break-all mac-window:select-text">
        {window.okouDesktop ? value : formatShortId(value)}
      </span>
      <CopyButton
        text={value}
        aria-label={copyLabel}
        className="size-6 p-1 [&>svg]:size-3"
      />
    </span>
  );
}

function ExpiryText({
  expiresAt,
  formatters,
}: {
  readonly expiresAt: string;
  readonly formatters: AuditFormatters;
}) {
  const { t } = useTranslation();
  return (
    <span className="text-muted-foreground">
      {t(
        ($) => {
          return $.auditHistory.detail.expiresAt;
        },
        { date: formatters.shortDateTime.format(new Date(expiresAt)) },
      )}
    </span>
  );
}

function PermissionList({
  event,
  summary,
  formatters,
}: {
  readonly event: AuditEvent;
  readonly summary: AuditEventPresentation;
  readonly formatters: AuditFormatters;
}) {
  if (summary.grants) {
    // One request usually grants everything until the same moment; say it once.
    const first = summary.grants[0]?.expiresAt ?? null;
    const shared = summary.grants.every((grant) => {
      return grant.expiresAt === first;
    })
      ? first
      : null;
    return (
      <>
        <ul className="flex flex-col gap-1.5">
          {summary.grants.map((grant) => {
            return (
              <li
                key={grant.permission}
                className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5"
              >
                <span className="text-foreground mac-window:select-text">
                  {grant.label}
                </span>
                {grant.label !== grant.permission && (
                  <code className="font-mono text-xs text-muted-foreground">
                    {grant.permission}
                  </code>
                )}
                {!shared && grant.expiresAt && (
                  <ExpiryText
                    expiresAt={grant.expiresAt}
                    formatters={formatters}
                  />
                )}
              </li>
            );
          })}
        </ul>
        {shared && (
          <p className="mt-1.5">
            <ExpiryText expiresAt={shared} formatters={formatters} />
          </p>
        )}
      </>
    );
  }
  const permissions = event.details.permissions ?? [];
  if (permissions.length === 0) {
    return null;
  }
  return (
    <ul className="flex flex-col gap-1.5">
      {permissions.map((grant) => {
        return (
          <li
            key={`${grant.permission}:${grant.action}:${grant.expiresAt ?? ""}`}
            className="flex flex-wrap items-baseline gap-x-2 gap-y-0.5"
          >
            <code className="font-mono text-xs text-foreground">
              {grant.permission}
            </code>
            <span className="text-muted-foreground">
              {auditPermissionActionText(grant.action)}
            </span>
            {grant.expiresAt && (
              <ExpiryText expiresAt={grant.expiresAt} formatters={formatters} />
            )}
          </li>
        );
      })}
    </ul>
  );
}

function AccessRow({
  event,
  formatters,
}: {
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
}) {
  const { t } = useTranslation();
  const { details } = event;
  if (details.allowed === undefined) {
    return null;
  }
  return (
    <DetailRow
      label={t(($) => {
        return $.auditHistory.detail.access;
      })}
    >
      <span>
        {details.allowed
          ? t(($) => {
              return $.auditHistory.detail.accessAllowed;
            })
          : t(($) => {
              return $.auditHistory.detail.accessBlocked;
            })}
      </span>
      {details.expiresAt && (
        <>
          {" · "}
          <ExpiryText expiresAt={details.expiresAt} formatters={formatters} />
        </>
      )}
    </DetailRow>
  );
}

function ConversationRow({ event }: { readonly event: AuditEvent }) {
  const { t } = useTranslation();
  const closeOnNavigate = useSet(closeSettingsModal$);
  if (!event.threadId) {
    return null;
  }
  const threadLabel =
    event.threadTitle?.trim() ||
    t(
      ($) => {
        return $.auditHistory.fallbacks.conversation;
      },
      { id: formatShortId(event.threadId, 4) },
    );
  return (
    <DetailRow
      label={t(($) => {
        return $.auditHistory.detail.conversation;
      })}
    >
      <Link
        pathname={ROUTES.chat}
        options={{ pathParams: { threadId: event.threadId } }}
        beforeNavigate={closeOnNavigate}
        className="inline-flex max-w-full items-center gap-1 text-foreground underline-offset-2 hover:underline"
      >
        <span className="truncate">{threadLabel}</span>
        <ArrowUpRight className="size-3.5 shrink-0" aria-hidden="true" />
      </Link>
    </DetailRow>
  );
}

function manageTarget(event: AuditEvent, summary: AuditEventPresentation) {
  if (event.type === "security" || isDeletedCustomConnector(event)) {
    return null;
  }
  if (event.type === "remote_device") {
    return event.deviceId && event.deviceName !== null
      ? deviceLink(event.deviceId)
      : null;
  }
  const searchParams = new URLSearchParams(
    event.customConnectorId
      ? { scope: "custom" }
      : { scope: "connected", keywords: summary.resource },
  );
  return { searchParams };
}

function ManageLink({
  event,
  summary,
}: {
  readonly event: AuditEvent;
  readonly summary: AuditEventPresentation;
}) {
  const { t } = useTranslation();
  const closeOnNavigate = useSet(closeSettingsModal$);
  const target = manageTarget(event, summary);
  if (!target) {
    return null;
  }
  return (
    <Link
      pathname={ROUTES.connectors}
      options={target}
      beforeNavigate={closeOnNavigate}
      className={cn(
        buttonVariants({ variant: "neutral", size: "sm" }),
        "no-underline",
      )}
    >
      {event.type === "remote_device"
        ? t(($) => {
            return $.auditHistory.detail.manageDevice;
          })
        : t(($) => {
            return $.auditHistory.detail.manageConnector;
          })}
      <ArrowUpRight className="size-3.5" aria-hidden="true" />
    </Link>
  );
}

// The identifiers support asks for, each copyable; a run also narrows the list
// to that run's events.
function TechnicalIdRows({
  event,
  onFilterByRun,
}: {
  readonly event: AuditEvent;
  readonly onFilterByRun: (runId: string) => void;
}) {
  const { t } = useTranslation();
  const eventIds = [...(event.relatedEventIds ?? []), event.id];

  return (
    <>
      {event.sessionId && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.sessionId;
          })}
        >
          <CopyableIdValue
            value={event.sessionId}
            copyLabel={t(($) => {
              return $.auditHistory.detail.copySessionId;
            })}
          />
        </DetailRow>
      )}
      {event.runId && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.run;
          })}
        >
          <span className="inline-flex items-center gap-1 mac-window:max-w-full">
            <button
              type="button"
              onPointerDown={startControlSelection}
              onClick={(click) => {
                if (event.runId && !selectsControlText(click)) {
                  onFilterByRun(event.runId);
                }
              }}
              aria-label={t(($) => {
                return $.auditHistory.detail.filterByRun;
              })}
              className="-ml-1 rounded px-1 py-0.5 font-mono text-foreground transition-colors hover:bg-state-hover hover:underline"
            >
              <span className="mac-window:break-all mac-window:select-text">
                {window.okouDesktop
                  ? event.runId
                  : formatShortId(event.runId, 4)}
              </span>
            </button>
            <CopyButton
              text={event.runId}
              aria-label={t(($) => {
                return $.auditHistory.detail.copyRunId;
              })}
              className="size-6 p-1 [&>svg]:size-3"
            />
          </span>
        </DetailRow>
      )}
      {event.requestId && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.requestId;
          })}
        >
          <CopyableIdValue
            value={event.requestId}
            copyLabel={t(($) => {
              return $.auditHistory.detail.copyRequestId;
            })}
          />
        </DetailRow>
      )}
      <DetailRow
        label={t(($) => {
          return $.auditHistory.detail.eventId;
        })}
      >
        <span className="flex flex-col gap-0.5">
          {eventIds.map((id) => {
            return (
              <CopyableIdValue
                key={id}
                value={id}
                copyLabel={t(($) => {
                  return $.auditHistory.detail.copyEventId;
                })}
              />
            );
          })}
        </span>
      </DetailRow>
    </>
  );
}

function TechnicalDetails({
  event,
  onFilterByRun,
}: {
  readonly event: AuditEvent;
  readonly onFilterByRun: (runId: string) => void;
}) {
  const { t } = useTranslation();
  const { details } = event;
  const requestTarget = [details.method, details.host]
    .filter(Boolean)
    .join(" ");
  return (
    <dl
      className={cn(DETAIL_GRID_CLASS, "pt-3 text-xs mac-window:select-text")}
    >
      <DetailRow
        label={t(($) => {
          return $.auditHistory.detail.operation;
        })}
      >
        <span className="font-mono">{details.operation ?? event.action}</span>
      </DetailRow>
      {requestTarget.length > 0 && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.request;
          })}
        >
          <span className="font-mono">{requestTarget}</span>
        </DetailRow>
      )}
      {details.status !== undefined && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.status;
          })}
        >
          <span className="font-mono tabular-nums">{details.status}</span>
        </DetailRow>
      )}
      {details.permission &&
        !(
          event.action === "device.access_changed" &&
          details.permission === "mac"
        ) && (
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.permission;
            })}
          >
            <span className="font-mono">{details.permission}</span>
          </DetailRow>
        )}
      {details.authMethod && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.authMethod;
          })}
        >
          <span className="font-mono">{details.authMethod}</span>
        </DetailRow>
      )}
      {details.changedFields && details.changedFields.length > 0 && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.changedFields;
          })}
        >
          <span className="font-mono">{details.changedFields.join(", ")}</span>
        </DetailRow>
      )}
      {details.exitCode !== undefined && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.exitCode;
          })}
        >
          <span className="font-mono tabular-nums">{details.exitCode}</span>
        </DetailRow>
      )}
      {details.reason && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.reason;
          })}
        >
          <span className="font-mono">{details.reason}</span>
        </DetailRow>
      )}
      <TechnicalIdRows event={event} onFilterByRun={onFilterByRun} />
    </dl>
  );
}

/**
 * What the row expands into: the exact grant, its account and conversation,
 * who made it and when, a way to manage that access, and the record's IDs
 * folded away for support.
 */
export function AuditEventDetail({
  event,
  summary,
  formatters,
  onFilterByRun,
}: {
  readonly event: AuditEvent;
  readonly summary: AuditEventPresentation;
  readonly formatters: AuditFormatters;
  readonly onFilterByRun: (runId: string) => void;
}) {
  const { t } = useTranslation();
  const hasPermissions =
    summary.grants !== null || (event.details.permissions?.length ?? 0) > 0;

  return (
    <div className="px-3 pb-4 pt-1 text-sm max-sm:px-2.5 sm:pl-14">
      <dl className={DETAIL_GRID_CLASS}>
        {hasPermissions && (
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.permissions;
            })}
          >
            <PermissionList
              event={event}
              summary={summary}
              formatters={formatters}
            />
          </DetailRow>
        )}
        <AccessRow event={event} formatters={formatters} />
        {summary.account && (
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.account;
            })}
          >
            <span className="mac-window:select-text">{summary.account}</span>
          </DetailRow>
        )}
        <ConversationRow event={event} />
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.actor;
          })}
        >
          <AuditActor actorType={event.actorType} />
        </DetailRow>
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.occurredAt;
          })}
        >
          <span className="tabular-nums">
            {formatters.fullDateTime.format(new Date(event.occurredAt))}
          </span>
        </DetailRow>
      </dl>
      <Collapsible.Root className="mt-3">
        <div className="flex flex-wrap items-center gap-2">
          <ManageLink event={event} summary={summary} />
          <Collapsible.Trigger
            className={cn(
              buttonVariants({ variant: "quiet", size: "sm" }),
              "group text-muted-foreground",
            )}
          >
            {t(($) => {
              return $.auditHistory.detail.technicalDetails;
            })}
            <ChevronDown
              className="size-3.5 group-data-panel-open:rotate-180 motion-safe:transition-transform motion-safe:duration-200"
              aria-hidden="true"
            />
          </Collapsible.Trigger>
        </div>
        <Collapsible.Panel className="h-[var(--collapsible-panel-height)] overflow-hidden data-ending-style:h-0 data-starting-style:h-0 motion-safe:transition-[height] motion-safe:duration-200 motion-safe:ease-out">
          <TechnicalDetails event={event} onFilterByRun={onFilterByRun} />
        </Collapsible.Panel>
      </Collapsible.Root>
    </div>
  );
}
