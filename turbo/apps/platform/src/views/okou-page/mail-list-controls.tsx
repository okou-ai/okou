import type { MailDraftStatus } from "@okouai/api-contracts/contracts/mail";
import { Toggle, ToggleGroup } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type {
  ThreadMailSignals,
  MailResult,
  ThreadMailFilter,
} from "../../signals/chat-page/thread-mail.ts";

export function MailFilters({
  signals,
  rows,
  batchTotal,
}: {
  readonly signals: Pick<ThreadMailSignals, "filter$" | "setFilter$">;
  readonly rows: readonly { readonly status: MailDraftStatus | null }[];
  readonly batchTotal?: number;
}) {
  const { t } = useTranslation();
  const filter = useGet(signals.filter$);
  const setFilter = useSet(signals.setFilter$);
  // A batch includes requested IDs whose individual read is still pending.
  const batch = batchTotal !== undefined;
  const counts = { all: batch ? batchTotal : rows.length, draft: 0, sent: 0 };
  for (const { status } of rows) {
    if (status === "draft" || status === "sent") {
      counts[status]++;
    }
  }
  const filters: readonly {
    readonly value: ThreadMailFilter;
    readonly label: string;
  }[] = [
    {
      value: "all",
      label: t(($) => {
        return $.chat.mail.manager.all;
      }),
    },
    {
      value: "draft",
      label: t(($) => {
        return $.chat.mail.manager.drafts;
      }),
    },
    {
      value: "sent",
      label: t(($) => {
        return $.chat.mail.manager.sent;
      }),
    },
  ];
  return (
    <ToggleGroup<ThreadMailFilter>
      aria-label={t(($) => {
        return $.chat.mail.manager.title;
      })}
      value={[filter]}
      onValueChange={(value) => {
        const next = value[0];
        if (next !== undefined) {
          setFilter(next);
        }
      }}
      className={batch ? "shrink-0 gap-1 px-4 py-2" : "gap-1"}
    >
      {filters.map((item) => {
        return (
          <Toggle
            key={item.value}
            value={item.value}
            {...(batch
              ? ({ variant: "filter", className: "h-8" } as const)
              : ({ variant: "quiet", size: "sm" } as const))}
            aria-label={item.label}
          >
            {item.label}
            <span
              className={
                batch ? "text-xs tabular-nums" : "text-xs text-muted-foreground"
              }
            >
              {counts[item.value]}
            </span>
          </Toggle>
        );
      })}
    </ToggleGroup>
  );
}

function useMailResultText(result: MailResult) {
  const { t } = useTranslation();
  if (
    result.queued > 0 &&
    result.notStarted === 0 &&
    result.awaitingConfirmation === 0
  ) {
    if (result.failed > 0) {
      return t(
        ($) => {
          return $.chat.mail.manager.resultQueuedFailed;
        },
        {
          succeeded: result.succeeded,
          queued: result.queued,
          failed: result.failed,
        },
      );
    }
    if (result.succeeded > 0) {
      return t(
        ($) => {
          return $.chat.mail.manager.resultQueued;
        },
        { succeeded: result.succeeded, queued: result.queued },
      );
    }
    return t(
      ($) => {
        return $.chat.mail.manager.resultQueuedOnly;
      },
      { queued: result.queued },
    );
  }
  if (result.notStarted > 0) {
    if (result.awaitingConfirmation > 0) {
      return t(
        ($) => {
          return $.chat.mail.manager.resultStoppedAwaiting;
        },
        {
          succeeded: result.succeeded,
          failed: result.failed,
          awaitingConfirmation: result.awaitingConfirmation,
          remaining: result.notStarted,
        },
      );
    }
    if (result.failed > 0) {
      return t(
        ($) => {
          return $.chat.mail.manager.resultStoppedFailed;
        },
        {
          succeeded: result.succeeded,
          failed: result.failed,
          remaining: result.notStarted,
        },
      );
    }
    return t(
      ($) => {
        return $.chat.mail.manager.resultStopped;
      },
      { succeeded: result.succeeded, remaining: result.notStarted },
    );
  }
  if (result.awaitingConfirmation > 0) {
    return t(
      ($) => {
        return $.chat.mail.manager.resultAwaiting;
      },
      {
        succeeded: result.succeeded,
        failed: result.failed,
        awaitingConfirmation: result.awaitingConfirmation,
      },
    );
  }
  return t(
    ($) => {
      return $.chat.mail.manager.result;
    },
    { succeeded: result.succeeded, failed: result.failed },
  );
}

export function MailResultText({
  result,
  showSkipped = false,
}: {
  readonly result: MailResult;
  readonly showSkipped?: boolean;
}) {
  const { t } = useTranslation();
  const summary = useMailResultText(result);
  return showSkipped
    ? t(
        ($) => {
          return $.chat.mail.manager.resultWithSkipped;
        },
        { summary, skipped: result.skipped },
      )
    : summary;
}
