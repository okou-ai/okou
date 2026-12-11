import type { MailProvider } from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cn } from "@okouai/ui";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { ChevronRight, Mail } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ReactNode } from "react";

import type {
  MailDraftBatchCardPreview,
  MailDraftBatchLinkSignals,
  MailDraftBatchSignals,
} from "../../signals/chat-page/mail-draft-batch.ts";
import {
  activeSidebarMailDraftBatch$,
  openThreadMailBatch$,
} from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import { MailDraftStatusBadge } from "./mail-draft-card.tsx";
import { useMailConnector } from "./use-mail-reconnect.ts";

// The shared Skeleton is a div; inside the card's button the placeholders stay
// phrasing content with the same token and pulse.
const BATCH_CARD_SKELETON_CLASS_NAME =
  "block rounded-lg bg-skeleton motion-safe:animate-skeleton-pulse";

export function MailDraftBatchCard({
  signals,
  children,
}: {
  readonly signals: MailDraftBatchLinkSignals;
  readonly children: ReactNode;
}) {
  const switches = useLoadable(featureSwitches$);
  const batch = useLoadable(signals.batch$);
  const resolved = batch.state === "hasData" ? batch.data : undefined;
  const cached = useGet(signals.cachedPreview$);
  const summary = useLastLoadable(
    resolved?.cardSummary$ ?? signals.cachedPreview$,
  );
  const unavailable =
    switches.state === "hasError" ||
    (switches.state === "hasData" &&
      !switches.data[FeatureSwitchKey.MailBatchSend]) ||
    batch.state === "hasError" ||
    resolved === null ||
    summary.state === "hasError" ||
    (summary.state === "hasData" && summary.data === null);
  return (
    <div
      data-testid={resolved ? "mail-draft-batch-card-shell" : undefined}
      className="flex h-[76px] w-full max-w-xl items-center"
    >
      {unavailable ? (
        children
      ) : (
        <MailDraftBatchCardContent
          link={signals}
          resolved={resolved}
          preview={
            summary.state === "hasData" ? (summary.data ?? cached) : cached
          }
        />
      )}
    </div>
  );
}

function BatchProviderIcon({ provider }: { readonly provider: MailProvider }) {
  const connector = useMailConnector(provider);
  return <ConnectorIcon icon={connector?.icon} size={23} />;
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

function useBatchCardLabels(
  resolved: MailDraftBatchSignals | undefined,
  preview: MailDraftBatchCardPreview | undefined,
) {
  const { t } = useTranslation();
  const reviewLabel = t(($) => {
    return $.chat.mail.batch.review;
  });
  const title = resolved?.title ?? preview?.title ?? reviewLabel;
  const count = resolved?.mailDraftIds.length ?? preview?.count;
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
  link,
  resolved,
  preview,
}: {
  readonly link: MailDraftBatchLinkSignals;
  readonly resolved: MailDraftBatchSignals | undefined;
  readonly preview: MailDraftBatchCardPreview | undefined;
}) {
  const open = useSet(openThreadMailBatch$);
  const signal = useGet(pageSignal$);
  const selected = useGet(activeSidebarMailDraftBatch$) === resolved;
  const {
    reviewLabel,
    title,
    progress,
    bouncedCount,
    description,
    badgeStatus,
    badge,
  } = useBatchCardLabels(resolved, preview);
  return (
    <button
      type="button"
      disabled={!resolved && !preview}
      aria-busy={!resolved}
      aria-label={reviewLabel}
      aria-description={[title, description, badge].filter(Boolean).join(" · ")}
      onClick={() => {
        detach(open(link, signal), Reason.DomCallback);
      }}
      className={cn(
        "flex h-full w-full items-center gap-3 rounded-[var(--okou-chat-card-radius)] border bg-card px-4 py-3 text-left transition-colors enabled:hover:bg-card-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring/50",
        selected ? "border-ring/60 bg-muted/20" : "border-border/70",
      )}
    >
      {!preview ? (
        <span
          aria-hidden="true"
          data-testid="mail-draft-batch-card-loading"
          className={cn(BATCH_CARD_SKELETON_CLASS_NAME, "size-10 shrink-0")}
        />
      ) : (
        <span className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border/50 bg-background">
          {preview.provider ? (
            <BatchProviderIcon provider={preview.provider} />
          ) : (
            <Mail size={23} />
          )}
        </span>
      )}
      <span className="min-w-0 flex-1">
        <span className="block truncate text-sm font-medium leading-5 text-foreground">
          {title}
        </span>
        {description ? (
          <span className="mt-0.5 block truncate text-xs text-muted-foreground">
            {progress}
            {bouncedCount ? (
              <>
                {progress ? " · " : null}
                <span className="text-destructive dark:text-red-300">
                  {bouncedCount}
                </span>
              </>
            ) : null}
          </span>
        ) : (
          <span
            aria-hidden="true"
            className={cn(BATCH_CARD_SKELETON_CLASS_NAME, "mt-1 h-3 w-16")}
          />
        )}
      </span>
      <span className="flex min-w-0 max-w-[45%] shrink-0 items-center gap-1.5 self-center">
        {!preview ? (
          <span
            aria-hidden="true"
            className={cn(
              BATCH_CARD_SKELETON_CLASS_NAME,
              "h-5 w-12 rounded-full",
            )}
          />
        ) : badge ? (
          <MailDraftStatusBadge status={badgeStatus}>
            {badge}
          </MailDraftStatusBadge>
        ) : null}
        <ChevronRight size={16} className="shrink-0" />
      </span>
    </button>
  );
}
