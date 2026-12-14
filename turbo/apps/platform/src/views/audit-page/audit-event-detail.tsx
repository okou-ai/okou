import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import { Button, CopyButton, DialogBody } from "@okouai/ui";
import { useSet } from "ccstate-react";
import { auditEventDetailRef$ } from "../../signals/audit-page/audit-page-signals.ts";
import { ArrowUpRight, X } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import { formatShortId } from "../../signals/audit-page/audit-page-model.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import { useAuditEventPresentation } from "./audit-event-row.tsx";
import { auditPermissionActionText } from "./audit-labels.ts";
import { AuditActor, AuditOutcome } from "./audit-shared.tsx";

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
  head = 6,
  tail = 4,
}: {
  readonly value: string;
  readonly copyLabel: string;
  readonly head?: number;
  readonly tail?: number;
}) {
  return (
    <span className="inline-flex items-center gap-1 font-mono tabular-nums">
      <span>{formatShortId(value, head, tail)}</span>
      <CopyButton
        text={value}
        aria-label={copyLabel}
        className="size-6 p-1 [&>svg]:size-3"
      />
    </span>
  );
}

function RunIdDetailRow({
  runId,
  onFilterByRun,
}: {
  readonly runId: string;
  readonly onFilterByRun: (runId: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <DetailRow
      label={t(($) => {
        return $.auditHistory.detail.run;
      })}
    >
      <div className="flex flex-wrap items-center gap-1">
        <button
          type="button"
          onClick={() => {
            onFilterByRun(runId);
          }}
          aria-label={t(($) => {
            return $.auditHistory.detail.filterByRun;
          })}
          className="-ml-1 rounded px-1 py-0.5 font-mono text-foreground transition-colors hover:bg-state-hover hover:underline"
        >
          {formatShortId(runId, 4, 4)}
        </button>
        <CopyButton
          text={runId}
          aria-label={t(($) => {
            return $.auditHistory.detail.copyRunId;
          })}
          className="size-6 p-1 [&>svg]:size-3"
        />
      </div>
    </DetailRow>
  );
}

function GrantedPermissions({
  grants,
  formatters,
}: {
  readonly grants: NonNullable<
    ReturnType<typeof useAuditEventPresentation>["grants"]
  >;
  readonly formatters: AuditFormatters;
}) {
  const { t } = useTranslation();
  const sharedExpiry = grants.every((grant) => {
    return grant.expiresAt === grants[0]?.expiresAt;
  })
    ? grants[0]?.expiresAt
    : null;
  const until = (date: string) => {
    return t(
      ($) => {
        return $.auditHistory.detail.expiresAt;
      },
      { date: formatters.fullDateTime.format(new Date(date)) },
    );
  };
  return (
    <DetailRow
      label={t(($) => {
        return $.auditHistory.detail.permissions;
      })}
    >
      <ul className="space-y-2">
        {grants.map((grant) => {
          return (
            <li key={grant.permission}>
              {grant.label}
              {!sharedExpiry && grant.expiresAt && (
                <div className="text-muted-foreground">
                  {until(grant.expiresAt)}
                </div>
              )}
            </li>
          );
        })}
      </ul>
      {sharedExpiry && (
        <p className="mt-2 text-muted-foreground">{until(sharedExpiry)}</p>
      )}
    </DetailRow>
  );
}

function AuditEventAccessRows({
  event,
  grants,
  formatters,
}: {
  readonly grants: ReturnType<typeof useAuditEventPresentation>["grants"];
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
}) {
  const { t } = useTranslation();
  const { details } = event;
  return (
    <>
      {grants ? (
        <GrantedPermissions grants={grants} formatters={formatters} />
      ) : (
        details.permissions &&
        details.permissions.length > 0 && (
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.permissions;
            })}
          >
            <ul className="space-y-1">
              {details.permissions.map((grant) => {
                return (
                  <li
                    key={`${grant.permission}:${grant.action}:${grant.expiresAt ?? ""}`}
                    className="font-mono"
                  >
                    {t(
                      ($) => {
                        return $.auditHistory.detail.permissionGrantItem;
                      },
                      {
                        permission: grant.permission,
                        action: auditPermissionActionText(grant.action),
                      },
                    )}
                    {grant.expiresAt && (
                      <span className="mt-0.5 block text-muted-foreground">
                        {t(
                          ($) => {
                            return $.auditHistory.detail.expiresAt;
                          },
                          {
                            date: formatters.fullDateTime.format(
                              new Date(grant.expiresAt),
                            ),
                          },
                        )}
                      </span>
                    )}
                  </li>
                );
              })}
            </ul>
          </DetailRow>
        )
      )}
      {details.allowed !== undefined && (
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
            <span className="mt-1 block text-muted-foreground">
              {t(
                ($) => {
                  return $.auditHistory.detail.expiresAt;
                },
                {
                  date: formatters.fullDateTime.format(
                    new Date(details.expiresAt),
                  ),
                },
              )}
            </span>
          )}
        </DetailRow>
      )}
    </>
  );
}

function AuditEventDetailExtras({ event }: { readonly event: AuditEvent }) {
  const { t } = useTranslation();
  const { details } = event;
  const requestTarget = [details.method, details.host]
    .filter(Boolean)
    .join(" ");

  return (
    <>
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
    </>
  );
}

function AuditEventTraceRows({
  event,
  onFilterByRun,
}: {
  readonly event: AuditEvent;
  readonly onFilterByRun: (runId: string) => void;
}) {
  const { t } = useTranslation();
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
        <RunIdDetailRow runId={event.runId} onFilterByRun={onFilterByRun} />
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
      {[...(event.relatedEventIds ?? []), event.id].map((id, index) => {
        const permission =
          event.details.permissions?.length ===
          (event.relatedEventIds?.length ?? 0) + 1
            ? event.details.permissions[index]
            : null;
        return (
          <DetailRow
            key={id}
            label={t(($) => {
              return $.auditHistory.detail.eventId;
            })}
          >
            {permission && (
              <div className="font-mono">{permission.permission}</div>
            )}
            <CopyableIdValue
              value={id}
              copyLabel={t(($) => {
                return $.auditHistory.detail.copyEventId;
              })}
            />
          </DetailRow>
        );
      })}
    </>
  );
}

function ConversationRow({ event }: { readonly event: AuditEvent }) {
  const { t } = useTranslation();
  if (!event.threadId) {
    return null;
  }
  const threadLabel =
    event.threadTitle?.trim() ||
    t(
      ($) => {
        return $.auditHistory.fallbacks.conversation;
      },
      { id: formatShortId(event.threadId, 4, 4) },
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
        className="inline-flex max-w-full items-center gap-1 text-foreground no-underline hover:underline"
      >
        <span className="truncate">{threadLabel}</span>
        <ArrowUpRight className="size-3 shrink-0" aria-hidden="true" />
      </Link>
    </DetailRow>
  );
}

export function AuditEventDetailPanel({
  event,
  formatters,
  onClose,
  onFilterByRun,
}: {
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
  readonly onClose: () => void;
  readonly onFilterByRun: (runId: string) => void;
}) {
  const { t } = useTranslation();
  const detailRef = useSet(auditEventDetailRef$);
  const presentation = useAuditEventPresentation(event);
  const heading = presentation.title;
  const resource = presentation.resource;
  const operationText = event.details.operation ?? event.action;

  return (
    <aside
      ref={detailRef}
      tabIndex={-1}
      aria-label={t(($) => {
        return $.auditHistory.detail.ariaLabel;
      })}
      className="flex h-full min-h-0 w-full flex-col bg-background outline-none"
    >
      {/* The artifact sidebar's header: a 56px bar over a hairline, the title
        and its summary line beside a quiet close control. */}
      <div className="flex min-h-14 shrink-0 items-center gap-3 border-b border-border/60 px-4 py-2">
        <div className="min-w-0 flex-1">
          <h2 className="line-clamp-2 break-words text-sm font-medium text-foreground">
            {heading}
          </h2>
          <p className="mt-0.5 truncate text-xs text-muted-foreground">
            {presentation.heading}
          </p>
        </div>
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          showTooltip
          tooltipSide="bottom"
          onClick={onClose}
          aria-label={t(($) => {
            return $.auditHistory.detail.close;
          })}
          className="shrink-0"
        >
          <X size={16} aria-hidden="true" />
        </Button>
      </div>

      <DialogBody className="min-h-0 flex-1 px-4 py-4">
        <AuditOutcome outcome={event.outcome} />
        <dl className="mt-4 grid grid-cols-[96px_1fr] gap-x-3 gap-y-3.5 text-xs">
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.occurredAt;
            })}
          >
            <span className="tabular-nums">
              {formatters.fullDateTime.format(new Date(event.occurredAt))}
            </span>
            <span className="mt-0.5 block text-muted-foreground">
              {formatters.timeZone}
            </span>
          </DetailRow>
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.actor;
            })}
          >
            <AuditActor actorType={event.actorType} />
          </DetailRow>
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.resource;
            })}
          >
            {resource.line}
          </DetailRow>
          <ConversationRow event={event} />
          <AuditEventAccessRows
            event={event}
            formatters={formatters}
            grants={presentation.grants}
          />
        </dl>
        <details
          key={event.id}
          className="mt-5 border-t border-divider/50 pt-4 text-xs"
        >
          <summary className="cursor-default text-muted-foreground">
            {t(($) => {
              return $.auditHistory.detail.technicalDetails;
            })}
          </summary>
          <dl className="mt-4 grid grid-cols-[96px_1fr] gap-x-3 gap-y-3.5">
            <DetailRow
              label={t(($) => {
                return $.auditHistory.detail.operation;
              })}
            >
              <span className="font-mono">{operationText}</span>
            </DetailRow>
            <AuditEventDetailExtras event={event} />
            <AuditEventTraceRows event={event} onFilterByRun={onFilterByRun} />
          </dl>
        </details>
      </DialogBody>

      <p className="shrink-0 border-t border-border/60 px-4 py-3 text-xs text-muted-foreground">
        {t(($) => {
          return $.auditHistory.detail.scopeNotice;
        })}
      </p>
    </aside>
  );
}
