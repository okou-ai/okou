import type {
  AutomationDisabledEvent,
  PurchasedCreditExpiryEvent,
} from "@okouai/api-contracts/contracts/feed";
import {
  normalizeRunFailureReason,
  type KnownRunFailureReason,
  type RunFailureReasonToken,
} from "@okouai/api-contracts/contracts/run-failure-reasons";
import { useGet, useLastResolved } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { ArrowUpRight, CircleCheck } from "lucide-react";
import type { TFunction } from "i18next";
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

const AUTOMATION_OBJECT_ROW =
  "relative mt-5 flex items-center justify-between gap-3 rounded-surface-compact bg-card px-4 py-3 text-left shadow-[0_1px_2px_rgb(37_33_33/0.04)] transition-[background-color,box-shadow] duration-150 ease-surface after:pointer-events-none after:absolute after:inset-0 after:rounded-[inherit] after:border after:border-border after:transition-[border-color] after:duration-150 after:ease-surface hover:bg-card hover:shadow-surface hover:after:border-control-border active:bg-state-pressed-overlay";

type FailureLabelFormatter = (t: TFunction<"common">) => string;

const PAUSED_FAILURE_LABELS = Object.freeze({
  execution_timeout: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.timeoutTitle;
    });
  },
  session_history_limit: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.sessionHistoryTitle;
    });
  },
  guest_root_filesystem_full: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.filesystemFullTitle;
    });
  },
  guest_home_filesystem_full: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.filesystemFullTitle;
    });
  },
  insufficient_credits: (t) => {
    return t(($) => {
      return $.chat.billing.outOfCredits;
    });
  },
  provider_insufficient_credits: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.providerBalanceTitle;
    });
  },
  invalid_api_key: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.invalidApiKeyTitle;
    });
  },
  invalid_credentials: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.invalidCredentialsTitle;
    });
  },
  terms_acceptance_required: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.termsTitle;
    });
  },
  account_verification_required: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.accountVerificationTitle;
    });
  },
  google_account_verification_required: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.googleAccountVerificationTitle;
    });
  },
  context_window_exceeded: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.contextWindowTitle;
    });
  },
  input_too_large: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.inputTooLargeTitle;
    });
  },
  provider_image_too_large: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.inputTooLargeTitle;
    });
  },
  output_token_limit: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.outputLimitTitle;
    });
  },
  provider_rate_limited: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.providerRateLimitedTitle;
    });
  },
  provider_overloaded: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.capacityTitle;
    });
  },
  provider_stream_timeout: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.providerStreamTimeoutTitle;
    });
  },
  provider_request_timeout: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.providerStreamTimeoutTitle;
    });
  },
  provider_queue_timeout: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.providerQueueTimeoutTitle;
    });
  },
  codex_access_program_unavailable: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.accessProgramTitle;
    });
  },
  provider_server_error: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.providerServerErrorTitle;
    });
  },
  provider_bad_request: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.providerBadRequestTitle;
    });
  },
  response_connection_lost: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.connectionLostTitle;
    });
  },
  safety_policy_refusal: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.safetyTitle;
    });
  },
  reconnect_required: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.reconnectTitle;
    });
  },
  unsupported_model: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.unavailableTitle;
    });
  },
  provider_model_restricted: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.unavailableTitle;
    });
  },
  usage_limit: (t) => {
    return t(($) => {
      return $.chat.errors.recovery.usageFallbackTitle;
    });
  },
  unknown: null,
  finalization_failed: null,
  heartbeat_failed: null,
  provider_stream_error: null,
  firewall_auth_failed: null,
  guest_memory_oom_killed: null,
  sandbox_dns_readiness_failed: null,
} satisfies Record<KnownRunFailureReason, FailureLabelFormatter | null>);

function resolvePausedFailureLabel(
  reason: RunFailureReasonToken | undefined,
  t: TFunction<"common">,
): string | null {
  if (!reason) {
    return null;
  }
  const formatter = PAUSED_FAILURE_LABELS[normalizeRunFailureReason(reason)];
  return formatter ? formatter(t) : null;
}

export function PlatformFeedEvent({
  entry,
  active,
}: {
  readonly entry: ReturnType<typeof createPlatformEventEntry>;
  readonly active: boolean;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const [dismissal, dismiss] = useLoadableSet(entry.dismiss$);
  const [activation, enable] = useLoadableSet(entry.enable$);
  const { content } = entry.item;
  const busy = activation.state === "loading" || dismissal.state === "loading";
  const dismissProps = {
    disabled: busy,
    pending: dismissal.state === "loading",
    onClick: () => {
      detach(dismiss(signal), Reason.DomCallback);
    },
  };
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
            <PausedAutomationDetails
              id={entry.item.id}
              active={active}
              content={content}
            />
          </ForYouCardBody>
          <PausedAutomationFooter
            disabledAt={content.disabledAt}
            busy={busy}
            enabling={activation.state === "loading"}
            dismissProps={dismissProps}
            onEnable={() => {
              detach(enable(content.automationId, signal), Reason.DomCallback);
            }}
          />
        </>
      )}
      {!busy &&
        (activation.state === "hasError" || dismissal.state === "hasError") && (
          <p role="alert" className="mt-3 text-sm text-destructive">
            {t(($) => {
              return content.eventType === "purchased-credit-expiry"
                ? $.feedEvents.creditExpiry.dismissFailed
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

function PausedAutomationDetails({
  id,
  active,
  content,
}: {
  readonly id: string;
  readonly active: boolean;
  readonly content: AutomationDisabledEvent["content"];
}) {
  const { t } = useTranslation();
  const failureReason = resolvePausedFailureLabel(content.lastFailureReason, t);
  return (
    <>
      <ForYouCardHeading
        id={id}
        active={active}
        title={t(($) => {
          return $.feedEvents.automationDisabled.title;
        })}
        source={
          <span className="text-[13px] text-muted-foreground">
            {t(($) => {
              return $.feedEvents.automationDisabled.systemSource;
            })}
          </span>
        }
      />
      <p className="mt-2 text-sm leading-6 text-pretty text-muted-foreground">
        {t(
          ($) => {
            return $.feedEvents.automationDisabled.reason;
          },
          { count: content.consecutiveFailures },
        )}
        {failureReason ? (
          <>
            {" "}
            <span className="font-medium text-foreground">
              {t(
                ($) => {
                  return $.feedEvents.automationDisabled.lastError;
                },
                { reason: failureReason },
              )}
            </span>
          </>
        ) : null}
      </p>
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
        className={AUTOMATION_OBJECT_ROW}
        aria-label={t(($) => {
          return $.feedEvents.automationDisabled.viewAutomation;
        })}
      >
        <span className="min-w-0 flex-1">
          <span className="block truncate text-sm font-medium leading-5 text-foreground">
            {content.automationName}
          </span>
          {content.automationDescription ? (
            <span className="mt-0.5 block truncate text-[13px] leading-5 text-muted-foreground">
              {content.automationDescription}
            </span>
          ) : null}
        </span>
        <ArrowUpRight
          aria-hidden
          className="size-4 shrink-0 text-muted-foreground"
        />
      </Link>
      {content.recoveryScheduled ? (
        <p className="mt-3 text-xs leading-5 text-muted-foreground">
          {t(($) => {
            return $.feedEvents.automationDisabled.recoveryScheduled;
          })}
        </p>
      ) : null}
    </>
  );
}

function PausedAutomationFooter({
  disabledAt,
  busy,
  enabling,
  dismissProps,
  onEnable,
}: {
  readonly disabledAt: string;
  readonly busy: boolean;
  readonly enabling: boolean;
  readonly dismissProps: {
    readonly disabled: boolean;
    readonly pending: boolean;
    readonly onClick: () => void;
  };
  readonly onEnable: () => void;
}) {
  const { t } = useTranslation();
  const dateTimeFormat = useLastResolved(displayZonedDateTimeFormat$);
  return (
    <footer className="mt-5 flex shrink-0 flex-wrap items-center justify-between gap-3">
      {dateTimeFormat ? (
        <time
          dateTime={disabledAt}
          className="text-[13px] tabular-nums text-muted-foreground"
        >
          {t(
            ($) => {
              return $.feedEvents.automationDisabled.disabledAt;
            },
            {
              time: dateTimeFormat.format(new Date(disabledAt)),
            },
          )}
        </time>
      ) : null}
      <div className="ml-auto flex flex-wrap items-center gap-2">
        <Button variant="quiet" size="sm" {...dismissProps}>
          {t(($) => {
            return $.chat.agentSuggestions.dismiss;
          })}
        </Button>
        <Button
          variant="default"
          size="sm"
          disabled={busy}
          pending={enabling}
          onClick={onEnable}
        >
          {t(($) => {
            return $.feedEvents.automationDisabled.enable;
          })}
        </Button>
      </div>
    </footer>
  );
}
