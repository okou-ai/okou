import type { AuditEvent } from "@okouai/api-contracts/contracts/audit-events";
import {
  CopyButton,
  IconButton,
  Sheet,
  SheetClose,
  SheetContent,
  SheetDescription,
  SheetTitle,
} from "@okouai/ui";
import { ArrowUpRight, X } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import type { AuditFormatters } from "../../signals/locale-formatters.ts";
import { formatShortId } from "../../signals/audit-page/audit-page-model.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import { useAuditEventPresentation } from "./audit-event-row.tsx";
import {
  auditEventHeading,
  auditPermissionActionText,
} from "./audit-labels.ts";
import {
  AuditActor,
  AuditOutcome,
  useAuditResourceLine,
} from "./audit-shared.tsx";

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

function AuditEventAccessRows({
  event,
  formatters,
}: {
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
}) {
  const { t } = useTranslation();
  const { details } = event;
  return (
    <>
      {details.permissions && details.permissions.length > 0 && (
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

function AuditEventDetailExtras({
  event,
  formatters,
}: {
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
}) {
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
      {details.permission && (
        <DetailRow
          label={t(($) => {
            return $.auditHistory.detail.permission;
          })}
        >
          <span className="font-mono">{details.permission}</span>
        </DetailRow>
      )}
      <AuditEventAccessRows event={event} formatters={formatters} />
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
  const threadLabel =
    event.threadTitle?.trim() ||
    (event.threadId
      ? t(
          ($) => {
            return $.auditHistory.fallbacks.conversation;
          },
          { id: formatShortId(event.threadId, 4, 4) },
        )
      : null);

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
      {event.threadId && threadLabel && (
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
      )}
      {event.runId && (
        <RunIdDetailRow runId={event.runId} onFilterByRun={onFilterByRun} />
      )}
      <DetailRow
        label={t(($) => {
          return $.auditHistory.detail.eventId;
        })}
      >
        <CopyableIdValue
          value={event.id}
          copyLabel={t(($) => {
            return $.auditHistory.detail.copyEventId;
          })}
        />
      </DetailRow>
    </>
  );
}

function DetailCloseButton({
  inSheet,
  onClose,
}: {
  readonly inSheet: boolean;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const label = t(($) => {
    return $.auditHistory.detail.close;
  });
  if (inSheet) {
    return (
      <SheetClose
        render={
          <IconButton
            type="button"
            aria-label={label}
            className="size-7 shrink-0 text-muted-foreground"
          />
        }
      >
        <X className="size-4" aria-hidden="true" />
      </SheetClose>
    );
  }
  return (
    <IconButton
      type="button"
      onClick={onClose}
      aria-label={label}
      className="size-7 shrink-0 text-muted-foreground"
    >
      <X className="size-4" aria-hidden="true" />
    </IconButton>
  );
}

export function AuditEventDetailPanel({
  event,
  formatters,
  onClose,
  onFilterByRun,
  bordered = true,
  inSheet = false,
}: {
  readonly event: AuditEvent;
  readonly formatters: AuditFormatters;
  readonly onClose: () => void;
  readonly onFilterByRun: (runId: string) => void;
  readonly bordered?: boolean;
  readonly inSheet?: boolean;
}) {
  const { t } = useTranslation();
  const presentation = useAuditEventPresentation(event, formatters);
  const heading = presentation.title;
  const resource = useAuditResourceLine(event);
  const operationText = event.details.operation ?? event.action;

  return (
    <section
      aria-label={t(($) => {
        return $.auditHistory.detail.ariaLabel;
      })}
      className={
        bordered
          ? "flex h-full min-h-0 flex-col border-l border-divider/50 bg-card p-5"
          : "flex h-full min-h-0 flex-col bg-card p-5"
      }
    >
      <div className="mb-4 flex items-start justify-between gap-2">
        <div className="min-w-0">
          <h2 className="text-sm font-semibold text-foreground">{heading}</h2>
          <p className="mt-1 break-words text-xs text-muted-foreground">
            {presentation.heading} · {resource.line}
          </p>
        </div>
        <DetailCloseButton inSheet={inSheet} onClose={onClose} />
      </div>

      <AuditOutcome outcome={event.outcome} />

      <div className="mt-5 min-h-0 flex-1 overflow-y-auto">
        <dl className="grid grid-cols-[96px_1fr] gap-x-3 gap-y-3.5 text-xs">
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
              return $.auditHistory.detail.operation;
            })}
          >
            <span className="font-mono">{operationText}</span>
          </DetailRow>
          <DetailRow
            label={t(($) => {
              return $.auditHistory.detail.resource;
            })}
          >
            <span>{resource.primary}</span>
            {resource.secondary && (
              <span className="mt-0.5 block text-muted-foreground">
                {resource.secondary}
              </span>
            )}
            {resource.kindLabel && (
              <span className="mt-0.5 block text-muted-foreground">
                {t(
                  ($) => {
                    return $.auditHistory.detail.connectionSubtitle;
                  },
                  { kind: resource.kindLabel },
                )}
              </span>
            )}
            {resource.deleted && (
              <span className="mt-0.5 block text-muted-foreground">
                {t(($) => {
                  return $.auditHistory.deletedMarker;
                })}
              </span>
            )}
          </DetailRow>
          <AuditEventDetailExtras event={event} formatters={formatters} />
          <AuditEventTraceRows event={event} onFilterByRun={onFilterByRun} />
        </dl>
      </div>

      <p className="mt-5 shrink-0 border-t border-divider/50 pt-4 text-xs text-muted-foreground">
        {t(($) => {
          return $.auditHistory.detail.scopeNotice;
        })}
      </p>
    </section>
  );
}

export function AuditDetailSheet({
  event,
  formatters,
  onClose,
  onFilterByRun,
}: {
  readonly event: AuditEvent | null;
  readonly formatters: AuditFormatters;
  readonly onClose: () => void;
  readonly onFilterByRun: (runId: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <Sheet
      open={event !== null}
      onOpenChange={(open) => {
        if (!open) {
          onClose();
        }
      }}
    >
      <SheetContent
        side="right"
        showCloseButton={false}
        className="w-full gap-0 p-0 sm:max-w-sm"
      >
        <SheetTitle className="sr-only">
          {event
            ? auditEventHeading(event)
            : t(($) => {
                return $.auditHistory.detail.ariaLabel;
              })}
        </SheetTitle>
        <SheetDescription className="sr-only">
          {t(($) => {
            return $.auditHistory.detail.scopeNotice;
          })}
        </SheetDescription>
        {event && (
          <AuditEventDetailPanel
            event={event}
            formatters={formatters}
            onClose={onClose}
            onFilterByRun={onFilterByRun}
            bordered={false}
            inSheet
          />
        )}
      </SheetContent>
    </Sheet>
  );
}
