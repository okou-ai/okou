import type { MouseEvent } from "react";
import { useGet, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  ArrowRight,
  Check,
  Loader2,
  X,
  CircleCheck,
  CircleMinus,
  Clock,
  EyeOff,
  SquarePen,
  Send,
} from "lucide-react";
import { Button, buttonVariants, cn } from "@okouai/ui";
import type { SuggestionOption } from "@okouai/api-contracts/contracts/feed";
import {
  suggestionDirectionItemId$,
  type AgentSuggestionEntry,
  closeSettledSuggestion$,
  retryAgentSuggestion$,
  submitSuggestionFeedbackWithUndo$,
} from "../../signals/okou-page/agent-suggestion-session.ts";
import {
  openSuggestionDirection$,
  startAgentSuggestion$,
  suggestionDirectionComposer$,
  suggestionDirectionExpanded$,
  suggestionDirectionPanelOnRef$,
  unfoldSuggestionDirection$,
} from "../../signals/okou-page/agent-suggestions.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { captureSuggestionCard } from "../../lib/posthog.ts";
import { Link } from "../router/link.tsx";
import { ForYouCardAction } from "./for-you-card-action.tsx";
import { ForYouCardBody } from "./for-you-card-body.tsx";
import { ForYouCardHeading } from "./for-you-card-heading.tsx";
import { ChatComposer } from "./composer.tsx";

// Option rows and the direction trigger share one shape. Their outer edges sit
// on the card's content column, the heading's left edge, and their text is
// inset inside them.
const SUGGESTION_ROW =
  "h-auto min-h-14 w-full justify-between gap-3 whitespace-normal px-4 py-3 text-left text-sm font-normal";

// Surfaces inside the card take the in-card radius, below the card's own 20px.
const SUGGESTION_ROW_RADIUS = "rounded-surface-compact";

// An option is a raised button on the card whose text can still be selected;
// the direction trigger stays a quiet input-like row in the muted fill, the
// gray ramp's Linen stop that the brand's Off White sits on. The option's
// outline is a real hairline border on a pointer-transparent layer, so it
// rounds to device pixels exactly like the feedback buttons' border beside it,
// yet takes no width. Hover lifts the option and firms its outline while it
// stays white, so it never reads as the filled direction row below it; the
// pressed overlay is the only fill change. Fill, lift and outline share one
// timing.
const SUGGESTION_OPTION =
  "relative bg-card text-foreground shadow-[0_1px_2px_rgb(37_33_33/0.04)] transition-[background-color,box-shadow] duration-150 ease-surface after:pointer-events-none after:absolute after:inset-0 after:rounded-[inherit] after:border after:border-border after:transition-[border-color] after:duration-150 after:ease-surface hover:bg-card hover:shadow-surface hover:after:border-control-border active:bg-state-pressed-overlay";

/**
 * A pointer click that leaves text selected inside the option ends a drag to
 * select that text, so it is not a choice; the next click chooses. Keyboard
 * activation has no pointer press and always chooses.
 */
function selectsOptionText(event: MouseEvent<HTMLElement>) {
  if (event.detail === 0) {
    return false;
  }
  const selection = event.currentTarget.ownerDocument.getSelection();
  return (
    selection !== null &&
    !selection.isCollapsed &&
    selection.rangeCount > 0 &&
    event.currentTarget.contains(
      selection.getRangeAt(0).commonAncestorContainer,
    )
  );
}

function SuggestionOptionContent({
  option,
}: {
  readonly option: SuggestionOption;
}) {
  return (
    <span className="flex min-w-0 flex-1 flex-col gap-0.5 wrap-break-word">
      <span className="font-medium leading-6">{option.label}</span>
      {option.description && (
        <span className="text-[13px] leading-5 text-pretty text-muted-foreground">
          {option.description}
        </span>
      )}
    </span>
  );
}

function CloseSettledSuggestion({
  entry,
}: {
  readonly entry: AgentSuggestionEntry;
}) {
  const { t } = useTranslation();
  const close = useSet(closeSettledSuggestion$);
  return (
    <Button
      type="button"
      variant="quiet"
      size="icon-xs"
      showTooltip
      aria-label={t(($) => {
        return $.chat.agentSuggestions.closeFeedback;
      })}
      onClick={() => {
        close(entry);
      }}
    >
      <X />
    </Button>
  );
}

/** Rows below the waiting cards keep their card's title to stay identifiable. */
function SettledSuggestionTitle({ title }: { readonly title: string }) {
  return (
    <p className="mt-1 truncate pl-6 text-xs leading-5 text-muted-foreground">
      {title}
    </p>
  );
}

export function SuggestionSentNotice({
  entry,
  threadId,
}: {
  readonly entry: AgentSuggestionEntry;
  readonly threadId: string | null;
}) {
  const { t } = useTranslation();
  const sending = useLoadable(entry.sending$);
  const failed = threadId === null && sending.state === "hasError";
  return (
    <div className="rounded-xl border border-border bg-card p-3">
      <div className="flex items-center gap-2">
        {threadId === null && !failed ? (
          <Loader2
            aria-hidden
            className="size-4 shrink-0 animate-spin text-muted-foreground"
          />
        ) : failed ? (
          <X aria-hidden className="size-4 shrink-0 text-muted-foreground" />
        ) : (
          <Check
            aria-hidden
            className="size-4 shrink-0 text-muted-foreground"
          />
        )}
        <p
          role={failed ? "alert" : "status"}
          className="min-w-0 flex-1 text-sm leading-5 text-muted-foreground"
        >
          {failed
            ? sending.error instanceof Error
              ? sending.error.message
              : t(($) => {
                  return $.global.errors.requestFailed;
                })
            : threadId === null
              ? t(($) => {
                  return $.chat.agentSuggestions.sending;
                })
              : t(($) => {
                  return $.chat.agentSuggestions.messageSent;
                })}
        </p>
        {threadId !== null && (
          <Link
            pathname={ROUTES.chat}
            options={{ pathParams: { threadId } }}
            className={buttonVariants({ variant: "quiet", size: "sm" })}
          >
            {t(($) => {
              return $.chat.agentSuggestions.openChat;
            })}
            <ArrowRight aria-hidden />
          </Link>
        )}
        <CloseSettledSuggestion entry={entry} />
      </div>
      <SettledSuggestionTitle title={entry.item.content.title} />
    </div>
  );
}

function SuggestionSaveError({
  entry,
}: {
  readonly entry: AgentSuggestionEntry;
}) {
  const { t } = useTranslation();
  const result = useLoadable(entry.result$);
  const rootSignal = useGet(rootSignal$);
  const retry = useSet(retryAgentSuggestion$);
  const signal = useViewSignal();
  if (result.state !== "hasError") {
    return null;
  }
  return (
    <div
      role="alert"
      className="mt-3 flex items-center gap-3 rounded-xl border border-border bg-card p-3"
    >
      <p className="min-w-0 flex-1 text-sm text-muted-foreground">
        {entry.item.content.title}:{" "}
        {result.error instanceof Error
          ? result.error.message
          : t(($) => {
              return $.global.errors.requestFailed;
            })}
      </p>
      <Button
        type="button"
        variant="quiet"
        size="sm"
        onClick={() => {
          detach(retry(entry, rootSignal, signal), Reason.DomCallback);
        }}
      >
        {t(($) => {
          return $.chat.errors.recovery.tryAgain;
        })}
      </Button>
    </div>
  );
}

export function SuggestionSaveErrors({
  entries,
}: {
  readonly entries: readonly AgentSuggestionEntry[];
}) {
  return entries.map((entry) => {
    return <SuggestionSaveError key={entry.item.id} entry={entry} />;
  });
}

function SuggestionDirectionError({
  error,
  onRetry,
}: {
  readonly error: unknown;
  readonly onRetry: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div
      role="alert"
      className="flex items-center gap-2 px-4 py-3 text-sm text-muted-foreground"
    >
      <span className="min-w-0 flex-1">
        {error instanceof Error
          ? error.message
          : t(($) => {
              return $.global.errors.requestFailed;
            })}
      </span>
      <Button type="button" variant="quiet" size="sm" onClick={onRetry}>
        {t(($) => {
          return $.chat.errors.recovery.tryAgain;
        })}
      </Button>
    </div>
  );
}

/** The pen gives way to a spinner only once the wait is noticeable. */
function SuggestionDirectionMark({
  preparing,
}: {
  readonly preparing: boolean;
}) {
  return (
    <span className="relative size-4 shrink-0">
      <SquarePen
        aria-hidden
        className={cn(
          "absolute inset-0 size-4 text-muted-foreground",
          preparing && "animate-suggestion-direction-pen-out",
        )}
      />
      {preparing && (
        <Loader2
          aria-hidden
          className="absolute inset-0 size-4 animate-suggestion-direction-spinner-in text-muted-foreground opacity-0"
        />
      )}
    </span>
  );
}

/**
 * The card's own direction: an input row that unfolds into the composer in
 * place and folds back when the member presses elsewhere on the page. Folding
 * keeps the composer and its draft, so opening it again resumes the writing.
 */
function SuggestionDirection({
  entry,
}: {
  readonly entry: AgentSuggestionEntry;
}) {
  const { t } = useTranslation();
  const itemId = useGet(suggestionDirectionItemId$);
  const expanded = useGet(suggestionDirectionExpanded$);
  const prepared = useLoadable(suggestionDirectionComposer$);
  const open = useSet(openSuggestionDirection$);
  const unfold = useSet(unfoldSuggestionDirection$);
  const panelRef = useSet(suggestionDirectionPanelOnRef$);
  const signal = useViewSignal();
  const mine = itemId === entry.item.id;
  const composer = mine && prepared.state === "hasData" ? prepared.data : null;
  const failed = mine && prepared.state === "hasError";
  const unfolded = mine && expanded && (composer !== null || failed);
  const placeholder = t(($) => {
    return $.chat.agentSuggestions.customPlaceholder;
  });
  const openDirection = () => {
    if (composer) {
      unfold(composer, signal);
      return;
    }
    detach(open(entry, signal), Reason.DomCallback);
  };
  return (
    // The input row's height is padding the composer reaches back over, so
    // only the height the composer adds is interpolated: the panel grows from
    // the first frame and folds all the way. It clips its contents only while
    // it moves, so the open composer's focus veil and inline menus are never
    // cut.
    <section
      ref={panelRef}
      aria-label={placeholder}
      aria-busy={(mine && expanded && !unfolded) || undefined}
      data-open={unfolded}
      className={cn(
        "group/direction relative grid min-w-0 pt-14 duration-[420ms] ease-capability motion-safe:transition-[grid-template-rows,background-color]",
        SUGGESTION_ROW_RADIUS,
        unfolded
          ? "grid-rows-[1fr] bg-transparent"
          : "grid-rows-[0fr] bg-muted",
      )}
    >
      <div
        inert={!unfolded}
        className="-mt-14 min-h-0 min-w-0 group-data-[open=false]/direction:overflow-clip motion-safe:group-not-data-settled/direction:overflow-clip"
      >
        <div
          className={cn(
            "ease-out motion-safe:transition-[opacity,translate]",
            unfolded
              ? "translate-y-0 opacity-100 delay-100 duration-300"
              : "-translate-y-1 opacity-0 duration-150",
          )}
        >
          {failed ? (
            <SuggestionDirectionError
              error={prepared.error}
              onRetry={openDirection}
            />
          ) : composer ? (
            <div className="w-full min-w-0" data-chat-composer>
              <ChatComposer
                signals={composer}
                showPendingItems={false}
                layout="card"
              />
            </div>
          ) : null}
        </div>
      </div>
      <Button
        type="button"
        variant="quiet"
        inert={unfolded}
        aria-hidden={unfolded || undefined}
        className={cn(
          SUGGESTION_ROW,
          SUGGESTION_ROW_RADIUS,
          "absolute inset-x-0 top-0 bg-transparent text-muted-foreground transition-opacity ease-out hover:bg-transparent [&:hover]:bg-state-hover-overlay",
          unfolded
            ? "pointer-events-none opacity-0 duration-150"
            : "opacity-100 delay-150 duration-200",
        )}
        aria-description={t(($) => {
          return $.chat.agentSuggestions.customDirectionDescription;
        })}
        onClick={openDirection}
      >
        <span className="min-w-0 flex-1 leading-6">{placeholder}</span>
        <SuggestionDirectionMark preparing={mine && expanded && !unfolded} />
      </Button>
    </section>
  );
}

function SuggestionHeading({
  entry,
  active,
}: {
  readonly entry: AgentSuggestionEntry;
  readonly active: boolean;
}) {
  const { t } = useTranslation();
  const { item } = entry;
  const show = useSet(entry.show$);
  const recordClick = () => {
    captureSuggestionCard({
      eventName: "suggestion_card_action_clicked",
      properties: { ...show(), action: "view_source" },
    });
  };
  const sourceOption = item.content.options.find((option) => {
    return option.threadId !== null;
  });
  const sourceParts = item.content.options
    .flatMap((option) => {
      return option.draft.draftUserMessage?.parts ?? [];
    })
    .filter((part) => {
      return part.type === "chat_thread";
    });
  const sourcePart =
    sourceParts.find((part) => {
      return part.threadId === sourceOption?.threadId;
    }) ?? sourceParts[0];
  const sourceThreadId =
    sourceOption?.threadId ??
    (sourcePart?.type === "chat_thread" ? sourcePart.threadId : null);
  return (
    <ForYouCardHeading
      id={item.id}
      title={item.content.title}
      description={item.content.rationale}
      active={active}
      source={
        sourceThreadId ? (
          <Link
            pathname={ROUTES.chat}
            onClick={recordClick}
            onAuxClick={(event) => {
              if (event.button === 1) {
                recordClick();
              }
            }}
            options={{ pathParams: { threadId: sourceThreadId } }}
            className="-mx-1.5 -my-0.5 inline-block max-w-full truncate rounded-md px-1.5 py-0.5 text-[13px] text-muted-foreground underline decoration-border underline-offset-4 hover:bg-state-hover hover:text-foreground"
            aria-label={t(($) => {
              return $.chat.agentSuggestions.viewSource;
            })}
          >
            {sourcePart?.threadId === sourceThreadId
              ? sourcePart.titleSnapshot
              : t(($) => {
                  return $.chat.agentSuggestions.viewSource;
                })}
          </Link>
        ) : null
      }
    />
  );
}

export function AgentSuggestionCard({
  entry,
  active,
}: {
  readonly entry: AgentSuggestionEntry;
  readonly active: boolean;
}) {
  const { t } = useTranslation();
  const { item } = entry;
  const rootSignal = useGet(rootSignal$);
  const start = useSet(startAgentSuggestion$);
  const signal = useViewSignal();
  return (
    <article
      aria-labelledby={`suggestion-title-${item.id}`}
      className="flex flex-1 flex-col"
    >
      <ForYouCardBody>
        <SuggestionHeading entry={entry} active={active} />
        {/* Spare card height splits between the two section gaps, so the
            feedback row stays with the card instead of sitting under a gap.
            The upper gap stops at 48px, so a short card's options stay with
            their heading rather than floating mid-card. */}
        <div aria-hidden className="max-h-12 shrink-0 grow basis-5" />
        <div className="flex shrink-0 flex-col gap-3">
          {item.content.options.map((option, index) => {
            return (
              <Button
                key={option.id}
                type="button"
                variant="quiet"
                className={cn(
                  SUGGESTION_ROW,
                  SUGGESTION_ROW_RADIUS,
                  SUGGESTION_OPTION,
                  "select-text",
                )}
                aria-label={option.label}
                aria-description={[
                  option.description,
                  option.threadId
                    ? t(($) => {
                        return $.chat.agentSuggestions.editDraft;
                      })
                    : t(($) => {
                        return $.chat.agentSuggestions.sendNew;
                      }),
                ]
                  .filter(Boolean)
                  .join(" ")}
                onClick={(event) => {
                  if (selectsOptionText(event)) {
                    return;
                  }
                  detach(
                    start(
                      entry,
                      { option, position: index + 1 },
                      rootSignal,
                      signal,
                    ),
                    Reason.DomCallback,
                  );
                }}
              >
                <SuggestionOptionContent option={option} />
                {option.threadId ? (
                  <SquarePen
                    aria-hidden
                    className="shrink-0 text-muted-foreground"
                  />
                ) : (
                  <Send
                    aria-hidden
                    className="shrink-0 text-muted-foreground"
                  />
                )}
              </Button>
            );
          })}
          {active && <SuggestionDirection entry={entry} />}
        </div>
        <div aria-hidden className="shrink-0 grow basis-2" />
      </ForYouCardBody>
      <SuggestionFeedback entry={entry} />
    </article>
  );
}

function SuggestionFeedback({
  entry,
}: {
  readonly entry: AgentSuggestionEntry;
}) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const rootSignal = useGet(rootSignal$);
  const submitFeedback = useSet(submitSuggestionFeedbackWithUndo$);
  const feedbackActions = [
    {
      kind: "already_done" as const,
      label: t(($) => {
        return $.chat.agentSuggestions.done;
      }),
      Icon: CircleCheck,
    },
    {
      kind: "not_planned" as const,
      label: t(($) => {
        return $.chat.agentSuggestions.wontDo;
      }),
      Icon: CircleMinus,
    },
    {
      kind: "later" as const,
      label: t(($) => {
        return $.chat.agentSuggestions.later;
      }),
      Icon: Clock,
    },
    {
      kind: "less_like_this" as const,
      label: t(($) => {
        return $.chat.agentSuggestions.lessLikeThis;
      }),
      Icon: EyeOff,
    },
  ];
  return (
    <div
      role="group"
      aria-label={t(($) => {
        return $.chat.agentSuggestions.feedbackPrompt;
      })}
      className="grid shrink-0 grid-cols-2 gap-2 pt-2 @min-[42rem]/for-you:grid-cols-4"
    >
      {feedbackActions.map(({ kind, label, Icon }) => {
        return (
          <ForYouCardAction
            key={kind}
            icon={Icon}
            onClick={() => {
              detach(
                submitFeedback(entry, kind, rootSignal, signal),
                Reason.DomCallback,
              );
            }}
          >
            {label}
          </ForYouCardAction>
        );
      })}
    </div>
  );
}
