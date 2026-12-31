import { pageSignal$ } from "../../signals/page-signal.ts";
import { GmailBounceAccessCard } from "./gmail-bounce-access.tsx";
import { MailDraftRetry } from "./mail-draft-retry.tsx";
import { AlertCircle, ChevronRight } from "lucide-react";
import type {
  MailDraft,
  MailDraftStatus,
} from "@okouai/api-contracts/contracts/mail";
import type { PublicConnectorCatalogIcon } from "@okouai/api-contracts/contracts/connector-catalog";
import { cn } from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { ReactNode } from "react";

import { i18n } from "../../i18n/index.ts";
import {
  canRetryMailRead,
  type MailDraftSignals,
} from "../../signals/chat-page/mail-draft.ts";
import {
  activePanelMailDraftId$,
  openThreadMailDraft$,
} from "../../signals/chat-page/panel-coordinator.ts";
import {
  ChatActionCardBody,
  ChatActionCardSkeleton,
} from "./components/chat-action-card.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { useMailReconnect } from "./use-mail-reconnect.ts";

interface MailDraftCardProps {
  readonly signals: MailDraftSignals;
}

function statusLabel(status: MailDraftStatus): string {
  switch (status) {
    case "draft": {
      return i18n.t(($) => {
        return $.chat.mail.status.draft;
      });
    }
    case "queued": {
      return i18n.t(($) => {
        return $.chat.mail.status.queued;
      });
    }
    case "sending": {
      return i18n.t(($) => {
        return $.chat.mail.status.sending;
      });
    }
    case "sent": {
      return i18n.t(($) => {
        return $.chat.mail.status.sent;
      });
    }
    case "deleted": {
      return i18n.t(($) => {
        return $.chat.mail.status.deleted;
      });
    }
  }
}

// Show panel selection on the chevron. Restoring an open panel must not
// repaint the frame when the action finally identifies the draft.
export const MAIL_CARD_BUTTON_CLASS =
  "h-full w-full min-h-0 min-w-0 rounded-[inherit] text-left transition-colors aria-[current=true]:text-primary enabled:hover:bg-card-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring/50";

function mailDraftRecipients(draft: MailDraft): string {
  const firstRecipient = draft.to[0];
  if (!firstRecipient) {
    return i18n.t(($) => {
      return $.chat.mail.noRecipient;
    });
  }
  return draft.to.length === 1
    ? firstRecipient
    : `${firstRecipient} +${draft.to.length - 1}`;
}

/**
 * The tinted mail status pill. It is not the shared `Badge`, which is a neutral
 * outlined chip with no tone, so it owns its geometry, including the line
 * height an arbitrary font size does not carry. Without it the pill took an
 * ancestor's line height and measured 33.5px in chat prose but 24.5px in the
 * mail panel, with more space above and below the label than beside it.
 */
export function MailDraftStatusBadge({
  status,
  icon,
  title,
  children,
  className,
}: {
  readonly status:
    MailDraftStatus | "bounced" | "reconnect" | "failed" | "unknown";
  readonly icon?: ReactNode;
  readonly title?: string;
  readonly children: ReactNode;
  readonly className?: string;
}) {
  return (
    <span
      title={title}
      className={cn(
        "inline-flex min-w-0 max-w-full items-center gap-1 rounded-full px-2 py-[3px] text-[11px] font-medium leading-snug [&>svg]:size-3",
        status === "sent" &&
          "bg-emerald-500/10 text-emerald-700 dark:text-emerald-300",
        status === "queued" && "bg-sky-500/10 text-sky-700 dark:text-sky-300",
        (status === "draft" || status === "sending") &&
          "bg-amber-500/10 text-amber-700 dark:text-amber-300",
        (status === "bounced" ||
          status === "reconnect" ||
          status === "failed") &&
          "bg-destructive/10 text-destructive dark:text-red-300",
        (status === "deleted" || status === "unknown") &&
          "bg-muted text-muted-foreground",
        className,
      )}
    >
      {icon}
      <span className="truncate">{children}</span>
    </span>
  );
}

function MailDraftCardContent({
  draft,
  providerIcon,
  reconnecting,
}: {
  readonly draft: MailDraft;
  readonly providerIcon: PublicConnectorCatalogIcon | undefined;
  readonly reconnecting: boolean;
}) {
  const { t } = useTranslation();
  const bounced = Boolean(draft.bounces?.length);
  const deleted = draft.status === "deleted";
  const reconnect = draft.accessStatus === "reconnect";
  return (
    <ChatActionCardBody
      as="span"
      className="group-has-[[data-bounce-offer]]/mail:flex-row group-has-[[data-bounce-offer]]/mail:items-center group-has-[[data-bounce-offer]]/mail:[&>:last-child]:max-w-[45%]"
      icon={<ConnectorIcon icon={providerIcon} size={22} />}
      title={
        draft.subject ||
        t(($) => {
          return $.chat.mail.noSubject;
        })
      }
      description={t(
        ($) => {
          return $.chat.mail.toRecipients;
        },
        { recipients: mailDraftRecipients(draft) },
      )}
    >
      <MailDraftStatusBadge
        status={bounced ? "bounced" : reconnect ? "reconnect" : draft.status}
      >
        {bounced
          ? t(($) => {
              return $.chat.mail.status.bounced;
            })
          : reconnecting
            ? t(($) => {
                return $.chat.mail.reconnecting;
              })
            : reconnect
              ? t(($) => {
                  return $.chat.mail.needReconnect;
                })
              : draft.gmailReview === "trashed"
                ? t(($) => {
                    return $.chat.mail.gmailTrashed;
                  })
                : draft.gmailReview === "trashing"
                  ? t(($) => {
                      return $.chat.mail.batch.unknown;
                    })
                  : draft.gmailReview === "approval"
                    ? t(($) => {
                        return $.chat.mail.gmailRead;
                      })
                    : statusLabel(draft.status)}
      </MailDraftStatusBadge>
      {!deleted && <ChevronRight size={16} className="shrink-0" />}
    </ChatActionCardBody>
  );
}

function DeletedMailDraftCard({
  draft,
  providerIcon,
  subject,
}: {
  readonly draft: MailDraft;
  readonly providerIcon: PublicConnectorCatalogIcon | undefined;
  readonly subject: string;
}) {
  const { t } = useTranslation();
  return (
    <div
      aria-disabled="true"
      aria-label={
        draft.gmailReview === "trashed"
          ? [
              t(($) => {
                return $.chat.mail.gmailTrashed;
              }),
              subject,
            ].join(" · ")
          : t(
              ($) => {
                return $.chat.mail.deletedEmail;
              },
              {
                subject,
              },
            )
      }
      data-mail-draft-card
      data-mail-draft-status="deleted"
      className="h-full w-full cursor-default opacity-70"
    >
      <MailDraftCardContent
        draft={draft}
        providerIcon={providerIcon}
        reconnecting={false}
      />
    </div>
  );
}

function MailDraftCardState({ signals }: MailDraftCardProps) {
  const { t } = useTranslation();
  const draftLoadable = useLastLoadable(signals.draft$);
  const selectedMailDraftId = useGet(activePanelMailDraftId$);
  const openSidebar = useSet(openThreadMailDraft$);
  const page = useGet(pageSignal$);
  const { connectorIcon, reconnect, reconnectDisabled, reconnecting } =
    useMailReconnect(
      draftLoadable.state === "hasData" ? draftLoadable.data : null,
    );

  if (draftLoadable.state === "loading") {
    return <ChatActionCardSkeleton testId="mail-draft-card-loading" />;
  }
  if (
    draftLoadable.state === "hasError" &&
    canRetryMailRead(draftLoadable.error)
  ) {
    return (
      <MailDraftRetry signals={signals} error={draftLoadable.error} inline />
    );
  }
  if (draftLoadable.state === "hasError" || draftLoadable.data === null) {
    return (
      <ChatActionCardBody
        data-mail-draft-status="unavailable"
        icon={<AlertCircle size={22} className="text-muted-foreground" />}
        title={t(($) => {
          return $.chat.mail.unavailable;
        })}
      />
    );
  }

  const draft = draftLoadable.data;
  const deleted = draft.status === "deleted";
  const needsReconnect = draft.accessStatus === "reconnect";
  const selected = selectedMailDraftId === signals.mailDraftId;
  const subject =
    draft.subject ||
    t(($) => {
      return $.chat.mail.noSubjectPlain;
    });
  const openDraft = () => {
    openSidebar(signals.threadId, signals.mailDraftId, page);
  };
  const content = (
    <MailDraftCardContent
      draft={draft}
      providerIcon={connectorIcon}
      reconnecting={needsReconnect && reconnecting}
    />
  );

  if (deleted) {
    return (
      <DeletedMailDraftCard
        draft={draft}
        providerIcon={connectorIcon}
        subject={subject}
      />
    );
  }

  if (needsReconnect) {
    return (
      <button
        type="button"
        disabled={reconnectDisabled}
        onClick={reconnect}
        aria-label={t(
          ($) => {
            return $.chat.mail.reconnectToAccess;
          },
          {
            subject,
            provider: draft.provider === "gmail" ? "Gmail" : "Outlook",
          },
        )}
        data-mail-draft-card
        data-mail-draft-status={draft.status}
        className={cn(
          MAIL_CARD_BUTTON_CLASS,
          "disabled:cursor-wait disabled:opacity-70",
        )}
      >
        {content}
      </button>
    );
  }

  return (
    <>
      <button
        type="button"
        aria-label={t(
          ($) => {
            return $.chat.mail.openEmail;
          },
          {
            status: statusLabel(draft.status).toLocaleLowerCase(
              i18n.resolvedLanguage,
            ),
            subject,
          },
        )}
        data-mail-draft-card
        data-mail-draft-status={draft.status}
        onClick={openDraft}
        aria-current={selected}
        className={cn(MAIL_CARD_BUTTON_CLASS, "flex-1")}
      >
        {content}
      </button>
      {!selected && draft.provider === "gmail" && draft.status === "sent" ? (
        <GmailBounceAccessCard signals={signals} attached />
      ) : null}
    </>
  );
}

export function MailDraftCard({ signals }: MailDraftCardProps) {
  // The optional action shares the original frame with the mail summary.
  return (
    <div
      data-testid="mail-draft-card-shell"
      className="group/mail flex h-full w-full flex-col rounded-[inherit] @[640px]:flex-row"
    >
      <MailDraftCardState signals={signals} />
    </div>
  );
}
