import type {
  AutomationDisabledEvent,
  PurchasedCreditExpiryEvent,
} from "@okouai/api-contracts/contracts/feed";
import {
  useGet,
  useLastResolved,
  useLoadableState,
  useSet,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { CircleCheck } from "lucide-react";
import { useTranslation } from "react-i18next";
import { Button } from "@okouai/ui";
import {
  displayZonedDateTimeFormat$,
  numberFormat$,
} from "../../signals/locale-formatters.ts";
import type { createPlatformEventEntry } from "../../signals/okou-page/platform-feed-events.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { Link } from "../router/link.tsx";
import { ForYouCardAction } from "./for-you-card-action.tsx";
import { ForYouCardBody } from "./for-you-card-body.tsx";
import { ForYouCardHeading } from "./for-you-card-heading.tsx";

const CREDIT_DETAIL_ROW =
  "grid gap-1 py-4 @min-[24rem]/suggestion:py-5 @min-[24rem]/suggestion:grid-cols-[minmax(0,1fr)_minmax(0,1.5fr)] @min-[24rem]/suggestion:items-baseline @min-[24rem]/suggestion:gap-4";

export function PlatformFeedEvent({
  entry,
  active,
}: {
  readonly entry: ReturnType<typeof createPlatformEventEntry>;
  readonly active: boolean;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const enabled = useGet(entry.automationEnabled$);
  const dismissal = useLoadableState(entry.dismissal$);
  const dismiss = useSet(entry.dismiss$);
  const [activation, enable] = useLoadableSet(entry.enable$);
  const { content } = entry.item;
  // Once enabled, only the dismissal result matters, including on retries.
  const enabling = !enabled && activation.state === "loading";
  const busy = enabling || dismissal === "loading";
  const failed =
    dismissal === "hasError" || (!enabled && activation.state === "hasError");
  const dismissProps = {
    disabled: busy,
    pending: dismissal === "loading",
    onClick: () => {
      detach(dismiss(signal), Reason.DomCallback);
    },
  };
  const dismissButton = (
    <Button variant={enabled ? "default" : "quiet"} {...dismissProps}>
      {t(($) => {
        return $.chat.agentSuggestions.dismiss;
      })}
    </Button>
  );
  return (
    <article
      aria-labelledby={`suggestion-title-${entry.item.id}`}
      className="flex flex-1 flex-col"
    >
      {content.eventType === "purchased-credit-expiry" ? (
        <>
          <ForYouCardBody>
            <CreditExpiryDetails
              id={entry.item.id}
              active={active}
              content={content}
            />
          </ForYouCardBody>
          <footer className="grid shrink-0 pt-5">
            <ForYouCardAction icon={CircleCheck} {...dismissProps}>
              {t(($) => {
                return $.feedEvents.creditExpiry.acknowledge;
              })}
            </ForYouCardAction>
          </footer>
        </>
      ) : (
        <>
          <ForYouCardBody>
            <AutomationDetails
              id={entry.item.id}
              active={active}
              content={content}
              enabled={enabled}
            />
          </ForYouCardBody>
          <footer className="flex shrink-0 items-center justify-between gap-3 pt-5">
            <div className="flex flex-wrap items-center gap-2">
              {/* Keep the focused primary button when only dismissal remains. */}
              {enabled ? (
                dismissButton
              ) : (
                <Button
                  variant="default"
                  disabled={busy}
                  pending={enabling}
                  onClick={() => {
                    detach(
                      enable(content.automationId, signal),
                      Reason.DomCallback,
                    );
                  }}
                >
                  {t(($) => {
                    return $.feedEvents.automationDisabled.enable;
                  })}
                </Button>
              )}
              {!enabled && dismissButton}
            </div>
          </footer>
        </>
      )}
      {!busy && failed && (
        <p role="alert" className="mt-3 text-sm text-destructive">
          {t(($) => {
            return enabled || content.eventType === "purchased-credit-expiry"
              ? $.feedEvents.dismissFailed
              : $.feedEvents.automationDisabled.actionFailed;
          })}
        </p>
      )}
    </article>
  );
}

function CreditExpiryDetails({
  id,
  active,
  content,
}: {
  readonly id: string;
  readonly active: boolean;
  readonly content: PurchasedCreditExpiryEvent["content"];
}) {
  const { t } = useTranslation();
  const numberFormat = useGet(numberFormat$);
  const dateTimeFormat = useLastResolved(displayZonedDateTimeFormat$);
  return (
    <div className="flex flex-1 flex-col gap-4">
      <ForYouCardHeading
        id={id}
        active={active}
        title={
          content.daysBeforeExpiry === 1
            ? t(($) => {
                return $.feedEvents.creditExpiry.lastDay;
              })
            : t(($) => {
                return $.feedEvents.creditExpiry.week;
              })
        }
        source={
          <span className="text-[13px] text-muted-foreground">
            {t(($) => {
              return $.chat.agentSuggestions.forYou.sources.systemUpdates;
            })}
          </span>
        }
      />
      <dl className="my-auto divide-y divide-border">
        <div className={CREDIT_DETAIL_ROW}>
          <dt className="text-sm text-muted-foreground">
            {t(($) => {
              return $.feedEvents.creditExpiry.expiringCredits;
            })}
          </dt>
          <dd className="min-w-0 text-3xl font-medium tracking-tight wrap-break-word tabular-nums @min-[24rem]/suggestion:text-end">
            <span className="relative isolate before:pointer-events-none before:absolute before:-right-1 before:bottom-[0.02em] before:-left-1.25 before:-z-1 before:h-[0.38em] before:-rotate-2 before:rounded-[28%_9%_17%_8%/23%_35%_18%_26%] before:bg-primary/50 dark:before:bg-primary/32">
              {numberFormat.format(content.remainingCredits)}
            </span>
          </dd>
        </div>
        <div className={CREDIT_DETAIL_ROW}>
          <dt className="text-sm text-muted-foreground">
            {t(($) => {
              return $.feedEvents.creditExpiry.expiresAt;
            })}
          </dt>
          <dd className="min-w-0 text-sm font-medium leading-6 wrap-break-word @min-[24rem]/suggestion:text-end @min-[24rem]/suggestion:text-base">
            {dateTimeFormat ? (
              <time dateTime={content.creditExpiresAt}>
                {dateTimeFormat.format(new Date(content.creditExpiresAt))}
              </time>
            ) : null}
          </dd>
        </div>
      </dl>
    </div>
  );
}

function AutomationDetails({
  id,
  active,
  content,
  enabled,
}: {
  readonly id: string;
  readonly active: boolean;
  readonly content: AutomationDisabledEvent["content"];
  readonly enabled: boolean;
}) {
  const { t } = useTranslation();
  return (
    <>
      <ForYouCardHeading
        id={id}
        active={active}
        title={t(($) => {
          return enabled
            ? $.feedEvents.automationDisabled.enabledTitle
            : $.feedEvents.automationDisabled.title;
        })}
        description={content.automationDescription ?? undefined}
        source={
          <Link
            pathname={ROUTES.workflowDetailAutomations}
            options={{
              pathParams: { workflowId: content.workflowId },
              searchParams: new URLSearchParams({
                automationId: content.automationId,
                workspaceId: content.workspaceId,
              }),
            }}
            target="_blank"
            rel="noopener noreferrer"
            className="inline-block max-w-full truncate rounded-md text-sm text-muted-foreground underline decoration-border underline-offset-4 hover:bg-state-hover hover:text-foreground"
            aria-label={t(($) => {
              return $.feedEvents.automationDisabled.viewAutomation;
            })}
          >
            {content.automationName}
          </Link>
        }
      />
      {!enabled && <PauseDetails content={content} />}
    </>
  );
}

function PauseDetails({
  content,
}: {
  readonly content: AutomationDisabledEvent["content"];
}) {
  const { t } = useTranslation();
  const dateTimeFormat = useLastResolved(displayZonedDateTimeFormat$);
  return (
    <div className="mt-5 mb-6 space-y-3 rounded-surface-compact bg-muted p-4">
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return $.feedEvents.automationDisabled.systemSource;
        })}
      </p>
      <p className="text-base leading-6 text-foreground">
        {t(
          ($) => {
            return $.feedEvents.automationDisabled.reason;
          },
          { count: content.consecutiveFailures },
        )}
      </p>
      {content.recoveryScheduled && (
        <p className="text-sm leading-6 text-muted-foreground">
          {t(($) => {
            return $.feedEvents.automationDisabled.recoveryScheduled;
          })}
        </p>
      )}
      {dateTimeFormat ? (
        <time
          dateTime={content.disabledAt}
          className="block text-sm text-muted-foreground"
        >
          {t(
            ($) => {
              return $.feedEvents.automationDisabled.disabledAt;
            },
            {
              time: dateTimeFormat.format(new Date(content.disabledAt)),
            },
          )}
        </time>
      ) : null}
    </div>
  );
}
