import type { MailProvider } from "@okouai/api-contracts/contracts/mail";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { ChevronRight, Mail } from "lucide-react";
import { useTranslation } from "react-i18next";

import type {
  MailDraftBatchCardPreview,
  MailDraftBatchSignals,
} from "../../signals/chat-page/mail-draft-batch.ts";
import { openThreadMailBatch$ } from "../../signals/chat-page/panel-coordinator.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { threadMailLocation$ } from "../../signals/chat-page/thread-mail-location.ts";

import {
  ChatActionCardBody,
  ChatActionCardSkeleton,
} from "./components/chat-action-card.tsx";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import {
  MAIL_CARD_BUTTON_CLASS,
  MailDraftStatusBadge,
} from "./mail-draft-card.tsx";
import { useMailConnector } from "./use-mail-reconnect.ts";

export function MailDraftBatchCard({
  signals,
}: {
  readonly signals: MailDraftBatchSignals;
}) {
  const { t } = useTranslation();
  const summary = useLastLoadable(signals.cardSummary$);
  const preview =
    summary.state === "hasData" ? (summary.data ?? undefined) : undefined;
  const unavailable =
    summary.state === "hasError" ||
    (summary.state === "hasData" && summary.data === null);
  return (
    <div
      data-testid={preview ? "mail-draft-batch-card-shell" : undefined}
      className="h-full w-full rounded-[inherit]"
    >
      {unavailable ? (
        <ChatActionCardBody
          role="status"
          icon={<Mail size={22} />}
          title={t(($) => {
            return $.chat.approval.unavailable;
          })}
        />
      ) : (
        <MailDraftBatchCardContent signals={signals} preview={preview} />
      )}
    </div>
  );
}

function BatchProviderIcon({ provider }: { readonly provider: MailProvider }) {
  const connector = useMailConnector(provider);
  return <ConnectorIcon icon={connector?.icon} size={22} />;
}

function useBatchCardBadge(
  count: number | undefined,
  drafts: number,
  queued: number,
  sent: number,
  bounced: number,
): {
  readonly badge: string | null;
  readonly badgeStatus: "bounced" | "sent" | "queued" | "draft";
} {
  const { t } = useTranslation();
  if (bounced > 0 && count === 1) {
    return {
      badge: t(($) => {
        return $.chat.mail.status.bounced;
      }),
      badgeStatus: "bounced",
    };
  }
  if (sent === count) {
    return {
      badge: t(($) => {
        return $.chat.mail.status.sent;
      }),
      badgeStatus: "sent",
    };
  }
  if (queued === count) {
    return {
      badge: t(($) => {
        return $.chat.mail.status.queued;
      }),
      badgeStatus: "queued",
    };
  }
  if (drafts === count) {
    return {
      badge: t(($) => {
        return $.chat.mail.status.draft;
      }),
      badgeStatus: "draft",
    };
  }
  if (drafts > 0) {
    return {
      badge: t(
        ($) => {
          return $.chat.mail.batch.draftCount;
        },
        { count: drafts },
      ),
      badgeStatus: "draft",
    };
  }
  if (queued > 0) {
    return {
      badge: t(
        ($) => {
          return $.chat.mail.batch.queuedCount;
        },
        { count: queued },
      ),
      badgeStatus: "queued",
    };
  }
  return { badge: null, badgeStatus: "draft" };
}

/**
 * A multi-email batch keeps one status badge; its bounces join the progress
 * line instead of a second badge. A one-email batch already says Bounced in
 * its badge.
 */
function useBatchCardBouncedCount(
  count: number | undefined,
  bounced: number,
): string | null {
  const { t } = useTranslation();
  if (bounced === 0 || count === undefined || count < 2) {
    return null;
  }
  return t(
    ($) => {
      return $.chat.mail.batch.bouncedCount;
    },
    { count: bounced },
  );
}

function useBatchCardLabels(preview: MailDraftBatchCardPreview | undefined) {
  const { t } = useTranslation();
  const reviewLabel = t(($) => {
    return $.chat.mail.batch.review;
  });
  const title = preview?.title ?? reviewLabel;
  const count = preview?.count;
  const { drafts = 0, queued = 0, sent = 0, bounced = 0 } = preview ?? {};
  const { badge, badgeStatus } = useBatchCardBadge(
    count,
    drafts,
    queued,
    sent,
    bounced,
  );
  const progress = [
    count !== undefined &&
      t(
        ($) => {
          return $.chat.mail.batch.emailCount;
        },
        { count },
      ),
    sent > 0 &&
      sent !== count &&
      t(
        ($) => {
          return $.chat.mail.batch.sentCount;
        },
        { count: sent },
      ),
    queued > 0 &&
      queued !== count &&
      drafts > 0 &&
      t(
        ($) => {
          return $.chat.mail.batch.queuedCount;
        },
        { count: queued },
      ),
  ]
    .filter(Boolean)
    .join(" · ");
  const bouncedCount = useBatchCardBouncedCount(count, bounced);
  const description = [progress, bouncedCount].filter(Boolean).join(" · ");
  return {
    reviewLabel,
    title,
    progress,
    bouncedCount,
    description,
    badgeStatus,
    badge,
  };
}

function MailDraftBatchCardContent({
  signals,
  preview,
}: {
  readonly signals: MailDraftBatchSignals;
  readonly preview: MailDraftBatchCardPreview | undefined;
}) {
  const open = useSet(openThreadMailBatch$);
  const signal = useViewSignal();
  const location = useGet(threadMailLocation$);
  const selected =
    location?.view === "batch" &&
    location.threadId === signals.threadId &&
    location.batchId === signals.batchId;
  const {
    reviewLabel,
    title,
    progress,
    bouncedCount,
    description,
    badgeStatus,
    badge,
  } = useBatchCardLabels(preview);
  return (
    <button
      type="button"
      disabled={!preview}
      aria-busy={!preview}
      aria-label={reviewLabel}
      aria-description={[title, description, badge].filter(Boolean).join(" · ")}
      onClick={() => {
        open(signals.threadId, signals.batchId, signal);
      }}
      aria-current={selected}
      className={MAIL_CARD_BUTTON_CLASS}
    >
      {!preview ? (
        <ChatActionCardSkeleton testId="mail-draft-batch-card-loading" />
      ) : (
        <ChatActionCardBody
          as="span"
          icon={
            preview.provider ? (
              <BatchProviderIcon provider={preview.provider} />
            ) : (
              <Mail size={22} />
            )
          }
          title={title}
          description={
            <>
              {progress}
              {bouncedCount ? (
                <>
                  {progress ? " · " : null}
                  <span className="text-destructive dark:text-red-300">
                    {bouncedCount}
                  </span>
                </>
              ) : null}
            </>
          }
        >
          {badge && (
            <MailDraftStatusBadge status={badgeStatus}>
              {badge}
            </MailDraftStatusBadge>
          )}
          <ChevronRight size={16} className="shrink-0" />
        </ChatActionCardBody>
      )}
    </button>
  );
}
