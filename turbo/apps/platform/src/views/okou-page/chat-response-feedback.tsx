import type { ReactElement } from "react";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { ThumbsDown, ThumbsUp } from "lucide-react";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
  OkouAvatar,
  Textarea,
  Tooltip,
  TooltipContent,
  TooltipProvider,
  TooltipTrigger,
  cn,
} from "@okouai/ui";
import type { ChatResponseFeedbackReason } from "@okouai/api-contracts/contracts/chat-response-feedback";
import type { ChatResponseFeedbackSignals } from "../../signals/chat-page/chat-response-feedback.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

type FeedbackProps = {
  readonly signals: ChatResponseFeedbackSignals;
  readonly pending: boolean;
};

// Keep the trigger mounted through pending states so dialog focus can return.
function FeedbackTooltip({
  label,
  render,
}: {
  readonly label: string;
  readonly render: ReactElement;
}) {
  return (
    <TooltipProvider delay={300}>
      <Tooltip>
        <TooltipTrigger render={render} />
        <TooltipContent side="bottom">{label}</TooltipContent>
      </Tooltip>
    </TooltipProvider>
  );
}

function FeedbackThanks() {
  const { t } = useTranslation();
  return (
    <span role="status" className="pointer-events-none absolute inset-0 z-10">
      <OkouAvatar size={28} mood="happy" background={false} />
      <span className="sr-only">
        {t(($) => {
          return $.chat.responseFeedback.thanks;
        })}
      </span>
    </span>
  );
}

function FeedbackReasons({ signals, pending }: FeedbackProps) {
  const { t } = useTranslation();
  const draft = useGet(signals.draft$);
  const toggleReason = useSet(signals.toggleReason$);
  const reasons: readonly {
    value: ChatResponseFeedbackReason;
    label: string;
  }[] = [
    {
      value: "inaccurate",
      label: t(($) => {
        return $.chat.responseFeedback.reasons.inaccurate;
      }),
    },
    {
      value: "instructions",
      label: t(($) => {
        return $.chat.responseFeedback.reasons.instructions;
      }),
    },
    {
      value: "incomplete",
      label: t(($) => {
        return $.chat.responseFeedback.reasons.incomplete;
      }),
    },
    {
      value: "formatting",
      label: t(($) => {
        return $.chat.responseFeedback.reasons.formatting;
      }),
    },
    {
      value: "slow",
      label: t(($) => {
        return $.chat.responseFeedback.reasons.slow;
      }),
    },
    {
      value: "other",
      label: t(($) => {
        return $.chat.responseFeedback.reasons.other;
      }),
    },
  ];
  return (
    <div
      role="group"
      aria-label={t(($) => {
        return $.chat.responseFeedback.reasonsLabel;
      })}
      className="flex flex-wrap gap-2"
    >
      {reasons.map(({ value, label }) => {
        const selected = draft?.reasons.includes(value) ?? false;
        return (
          <Button
            key={value}
            type="button"
            variant="neutral"
            size="sm"
            disabled={pending}
            aria-pressed={selected}
            className={cn(
              "rounded-full",
              selected &&
                "border-primary bg-primary/10 text-selected-foreground",
            )}
            onClick={() => {
              toggleReason(value);
            }}
          >
            {label}
          </Button>
        );
      })}
    </div>
  );
}

function FeedbackForm({ signals, pending }: FeedbackProps) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const draft = useGet(signals.draft$);
  const mutation = useLoadable(signals.mutation$);
  const changeComment = useSet(signals.changeComment$);
  const submit = useSet(signals.submit$);
  const close = useSet(signals.close$);
  return (
    <form
      className="space-y-5"
      onSubmit={(event) => {
        event.preventDefault();
        detach(submit(pageSignal), Reason.DomCallback);
      }}
    >
      <FeedbackReasons signals={signals} pending={pending} />
      <Textarea
        aria-label={t(($) => {
          return $.chat.responseFeedback.commentLabel;
        })}
        placeholder={t(($) => {
          return $.chat.responseFeedback.commentPlaceholder;
        })}
        value={draft?.comment ?? ""}
        onChange={(event) => {
          changeComment(event.target.value);
        }}
        disabled={pending}
        maxLength={2000}
        rows={3}
        className="resize-none"
      />
      {mutation.state === "hasError" && (
        <p role="alert" className="text-sm text-destructive">
          {t(($) => {
            return $.chat.responseFeedback.submitFailed;
          })}
        </p>
      )}
      <DialogFooter>
        <Button
          type="button"
          variant="neutral"
          disabled={pending}
          onClick={close}
        >
          {t(($) => {
            return $.chat.actions.cancel;
          })}
        </Button>
        <Button type="submit" pending={pending}>
          {t(($) => {
            return $.chat.responseFeedback.submit;
          })}
        </Button>
      </DialogFooter>
    </form>
  );
}

function FeedbackDialogContent(props: FeedbackProps) {
  const { t } = useTranslation();
  return (
    <DialogContent
      maxWidth="md"
      closeLabel={t(($) => {
        return $.actions.close;
      })}
    >
      <DialogHeader className="pr-6">
        <DialogTitle>
          {t(($) => {
            return $.chat.responseFeedback.title;
          })}
        </DialogTitle>
        <DialogDescription>
          {t(($) => {
            return $.chat.responseFeedback.description;
          })}
        </DialogDescription>
      </DialogHeader>
      <FeedbackForm {...props} />
    </DialogContent>
  );
}

export function ChatResponseFeedbackActions({
  signals,
  eventId,
}: {
  readonly signals: ChatResponseFeedbackSignals;
  readonly eventId: string;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const feedback = useLastResolved(signals.feedback$);
  const mutation = useLoadable(signals.mutation$);
  const openEventId = useGet(signals.openEventId$);
  const celebrating = useGet(signals.celebratingEventId$) === eventId;
  const [liking, like] = useLoadableSet(signals.like$);
  const open = useSet(signals.open$);
  const close = useSet(signals.close$);
  const [removing, remove] = useLoadableSet(signals.remove$);
  const rating = feedback?.get(eventId)?.rating;
  const pending = mutation.state === "loading";
  const disabled = feedback === undefined || pending;
  const likeLabel =
    rating === "up"
      ? t(($) => {
          return $.chat.responseFeedback.removeLike;
        })
      : t(($) => {
          return $.chat.responseFeedback.like;
        });
  const dislikeLabel =
    rating === "down"
      ? t(($) => {
          return $.chat.responseFeedback.removeDislike;
        })
      : t(($) => {
          return $.chat.responseFeedback.dislike;
        });
  return (
    <Dialog
      open={openEventId === eventId}
      onOpenChange={(nextOpen, details) => {
        if (pending) {
          // Keep a submitted form attached until the server confirms it.
          details.cancel();
        } else if (nextOpen && rating === "down") {
          // A second click removes the vote rather than reopening the form.
          details.cancel();
          detach(remove(eventId, pageSignal), Reason.DomCallback);
        } else if (nextOpen) {
          open(eventId);
        } else {
          close();
        }
      }}
    >
      <span className="relative inline-flex">
        <FeedbackTooltip
          label={likeLabel}
          render={
            <Button
              type="button"
              variant="quiet"
              size="icon-xs"
              iconSize="sm"
              disabled={disabled}
              pending={liking.state === "loading"}
              aria-label={likeLabel}
              aria-pressed={rating === "up"}
              className={cn(
                "text-muted-foreground/60",
                rating === "up" &&
                  "text-foreground hover:bg-transparent hover:text-muted-foreground active:bg-transparent",
              )}
              onClick={() => {
                detach(like(eventId, pageSignal), Reason.DomCallback);
              }}
            >
              {!celebrating && (
                <ThumbsUp fill={rating === "up" ? "currentColor" : "none"} />
              )}
            </Button>
          }
        />
        {celebrating && <FeedbackThanks />}
      </span>
      <FeedbackTooltip
        label={dislikeLabel}
        render={
          <DialogTrigger
            disabled={disabled}
            aria-haspopup={rating === "down" ? undefined : "dialog"}
            render={
              <Button
                type="button"
                variant="quiet"
                size="icon-xs"
                iconSize="sm"
                disabled={disabled}
                pending={removing.state === "loading"}
                aria-label={dislikeLabel}
                aria-pressed={rating === "down"}
                className={cn(
                  "text-muted-foreground/60",
                  rating === "down" && "bg-gray-50 text-foreground",
                )}
              >
                <ThumbsDown />
              </Button>
            }
          />
        }
      />
      <FeedbackDialogContent signals={signals} pending={pending} />
    </Dialog>
  );
}
