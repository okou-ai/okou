import type { MailProvider } from "@okouai/api-contracts/contracts/mail";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { cn } from "@okouai/ui";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { ChevronRight, Mail } from "lucide-react";
import { useTranslation } from "react-i18next";
import type { ReactNode } from "react";

import type {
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

interface BatchProps {
  readonly signals: MailDraftBatchSignals;
}

export function MailDraftBatchCard({
  signals,
  children,
}: {
  readonly signals: MailDraftBatchLinkSignals;
  readonly children: ReactNode;
}) {
  const switches = useLoadable(featureSwitches$);
  const batch = useLoadable(signals.batch$);
  const enabled =
    switches.state === "hasData" &&
    switches.data[FeatureSwitchKey.MailBatchSend];
  const resolved = enabled && batch.state === "hasData" ? batch.data : null;
  return (
    <div
      data-testid={resolved ? "mail-draft-batch-card-shell" : undefined}
      className="h-[76px] w-full max-w-xl"
    >
      {resolved ? <MailDraftBatchCardContent signals={resolved} /> : children}
    </div>
  );
}

function BatchProviderIcon({ provider }: { readonly provider: MailProvider }) {
  const connector = useMailConnector(provider);
  return <ConnectorIcon icon={connector?.icon} size={23} />;
}

function MailDraftBatchCardContent({ signals }: BatchProps) {
  const { t } = useTranslation();
  const summary = useLastLoadable(signals.cardSummary$);
  const open = useSet(openThreadMailBatch$);
  const signal = useGet(pageSignal$);
  const selected = useGet(activeSidebarMailDraftBatch$) === signals;
  // The title, count and action are known up front, so the card stays
  // actionable while statuses load. Only the provider mark and status wait,
  // so neither swaps in after a placeholder glyph.
  const loading = summary.state === "loading";
  const values = summary.state === "hasData" ? summary.data : [];
  const count = signals.mailDraftIds.length;
  const provider = values[0]?.provider;
  const sharedProvider =
    provider &&
    values.every((row) => {
      return row.provider === provider;
    })
      ? provider
      : undefined;
  const drafts = values.filter((row) => {
    return row.status === "draft";
  }).length;
  const sent = values.filter((row) => {
    return row.status === "sent";
  }).length;
  const allSent = sent === count;
  const badge = allSent
    ? t(($) => {
        return $.chat.mail.status.sent;
      })
    : drafts === count
      ? t(($) => {
          return $.chat.mail.status.draft;
        })
      : drafts > 0
        ? t(
            ($) => {
              return $.chat.mail.batch.draftCount;
            },
            { count: drafts },
          )
        : null;
  const description = [
    t(
      ($) => {
        return $.chat.mail.batch.emailCount;
      },
      { count },
    ),
    sent > 0 && !allSent
      ? t(
          ($) => {
            return $.chat.mail.batch.sentCount;
          },
          { count: sent },
        )
      : null,
  ]
    .filter(Boolean)
    .join(" · ");
  return (
    <button
      type="button"
      aria-label={t(($) => {
        return $.chat.mail.batch.review;
      })}
      aria-description={[signals.title, description, badge]
        .filter(Boolean)
        .join(" · ")}
      onClick={() => {
        detach(open({ signals }, signal), Reason.DomCallback);
      }}
      className={cn(
        "flex h-full w-full items-center gap-3 rounded-[var(--okou-chat-card-radius)] border bg-card px-4 py-3 text-left transition-colors hover:bg-card-hover focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring/50",
        selected ? "border-ring/60 bg-muted/20" : "border-border/70",
      )}
    >
      {loading ? (
        <span
          aria-hidden="true"
          data-testid="mail-draft-batch-card-loading"
          className={cn(BATCH_CARD_SKELETON_CLASS_NAME, "size-10 shrink-0")}
        />
      ) : (
        <span className="flex size-10 shrink-0 items-center justify-center rounded-lg border border-border/50 bg-background">
          {sharedProvider ? (
            <BatchProviderIcon provider={sharedProvider} />
          ) : (
            <Mail size={23} />
          )}
        </span>
      )}
      <span className="min-w-0 flex-1">
        <span className="block truncate text-sm font-medium leading-5 text-foreground">
          {signals.title}
        </span>
        <span className="mt-0.5 block truncate text-xs text-muted-foreground">
          {description}
        </span>
      </span>
      <span className="flex min-w-0 max-w-[45%] shrink-0 items-center gap-1.5 self-center">
        {loading ? (
          <span
            aria-hidden="true"
            className={cn(
              BATCH_CARD_SKELETON_CLASS_NAME,
              "h-5 w-12 rounded-full",
            )}
          />
        ) : badge ? (
          <MailDraftStatusBadge status={allSent ? "sent" : "draft"}>
            {badge}
          </MailDraftStatusBadge>
        ) : null}
        <ChevronRight size={16} className="shrink-0" />
      </span>
    </button>
  );
}
