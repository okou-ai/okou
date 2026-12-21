import type { ReactElement, ReactNode } from "react";
import { useGet, useLastResolved, useLoadable, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import { Heart, ThumbsDown, ThumbsUp } from "lucide-react";
import {
  Button,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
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

function FeedbackDialogContent({
  open,
  ...props
}: FeedbackProps & { readonly open: boolean }) {
  const { t } = useTranslation();
  return (
    <DialogContent
      maxWidth="md"
      // Streaming can replace the registered trigger while the form is open.
      // Only return focus when the dialog actually closes.
      finalFocus={!open}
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

export function ChatResponseFeedbackDialog({
  signals,
  children,
}: {
  readonly signals: ChatResponseFeedbackSignals;
  readonly children: ReactNode;
}) {
  const mutation = useLoadable(signals.mutation$);
  const activeMutation = useGet(signals.mutation$);
  const open = useGet(signals.openRunId$) !== null;
  const close = useSet(signals.close$);
  const pending = activeMutation !== undefined && mutation.state === "loading";
  return (
    <Dialog
      open={open}
      onOpenChange={(nextOpen, details) => {
        if (pending) {
          // Keep a submitted form attached until the server confirms it.
          details.cancel();
        } else if (!nextOpen) {
          close();
        }
      }}
    >
      {children}
      <FeedbackDialogContent open={open} signals={signals} pending={pending} />
    </Dialog>
  );
}

// Lucide draws each thumb as one closed outline with the cuff as a stroke
// inside it, so filling the glyph for a saved rating swallows that stroke and
// the thumb reads as a mitten. A saved rating cuts a gap where the cuff stroke
// sits instead: one icon stroke wide (1.5 of 24 units, 1px at 16px) and on
// whole pixels at 1x and 2x, so the cuff stays a separate piece.
const RATED_CUFF_GAP = {
  up: "[mask-image:linear-gradient(to_right,#000_25%,transparent_25%_31.25%,#000_31.25%)]",
  down: "[mask-image:linear-gradient(to_right,#000_68.75%,transparent_68.75%_75%,#000_75%)]",
} as const;

function LikeButton({
  liked,
  celebrating,
  disabled,
  onClick,
}: {
  readonly liked: boolean;
  readonly celebrating: boolean;
  readonly disabled: boolean;
  readonly onClick: () => void;
}) {
  const { t } = useTranslation();
  const like = t(($) => {
    return $.chat.responseFeedback.like;
  });
  const likedLabel = t(($) => {
    return $.chat.responseFeedback.liked;
  });
  const label = liked ? likedLabel : like;
  return (
    <Button
      type="button"
      variant="quiet"
      size="xs"
      disabled={disabled}
      aria-label={label}
      aria-pressed={liked}
      className="group/feedback gap-1.25 px-1.5"
      onClick={onClick}
    >
      <span aria-hidden className="relative inline-flex size-4">
        <ThumbsUp
          fill={liked ? "currentColor" : "none"}
          className={cn(
            liked
              ? RATED_CUFF_GAP.up
              : "opacity-60 group-hover/feedback:opacity-100",
            celebrating && "motion-safe:animate-response-like",
          )}
        />
        {celebrating && (
          <Heart
            data-slot="response-like-heart"
            fill="currentColor"
            stroke="none"
            className="pointer-events-none absolute inset-0 hidden text-rose-500 motion-safe:block motion-safe:animate-response-like-heart"
          />
        )}
      </span>
      {/* Size to the wider translation so the next action never moves. */}
      <span
        data-alternate={liked ? like : likedLabel}
        className="text-action text-start after:invisible after:block after:h-0 after:content-[attr(data-alternate)]"
      >
        {label}
      </span>
    </Button>
  );
}

export function ChatResponseFeedbackActions({
  signals,
  runId,
}: {
  readonly signals: ChatResponseFeedbackSignals;
  readonly runId: string;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const isNewRun = useGet(signals.newResponseRunIds$).has(runId);
  const localFeedback = useGet(signals.localFeedback$);
  const restoredFeedback = useLastResolved(
    isNewRun ? signals.localFeedback$ : signals.feedback$,
  );
  const feedback = isNewRun ? localFeedback : restoredFeedback;
  const mutation = useLoadable(signals.mutation$);
  const activeMutation = useGet(signals.mutation$);
  const celebrating = useGet(signals.celebratingRunId$) === runId;
  const choice = useGet(signals.likeChoice$);
  const like = useSet(signals.like$);
  const [removing, remove] = useLoadableSet(signals.remove$);
  const open = useSet(signals.open$);
  const rating = feedback?.get(runId)?.rating;
  const pending = activeMutation !== undefined && mutation.state === "loading";
  const pendingLike = pending && choice?.runId === runId ? choice : undefined;
  const liked = pendingLike?.liked ?? rating === "up";
  const disliked = !pendingLike && rating === "down";
  const badResponse = t(($) => {
    return $.chat.responseFeedback.badResponse;
  });
  const dislikeButton = (
    <Button
      type="button"
      variant="quiet"
      size="icon-xs"
      disabled={feedback === undefined || pending}
      focusableWhenDisabled={pending}
      pending={removing.state === "loading"}
      aria-label={badResponse}
      aria-pressed={disliked}
      className="group/feedback text-muted-foreground/60"
      onClick={() => {
        if (disliked) {
          detach(remove(runId, pageSignal), Reason.DomCallback);
        } else {
          open(runId);
        }
      }}
    >
      <ThumbsDown
        aria-hidden
        fill={disliked ? "currentColor" : "none"}
        className={cn(
          "text-muted-foreground opacity-60 transition-colors group-hover/feedback:text-foreground group-hover/feedback:opacity-100",
          disliked && RATED_CUFF_GAP.down,
        )}
      />
    </Button>
  );
  return (
    <span
      role="group"
      aria-label={t(($) => {
        return $.chat.responseFeedback.label;
      })}
      className="inline-flex items-center gap-1"
    >
      <LikeButton
        liked={liked}
        celebrating={liked && celebrating}
        disabled={feedback === undefined || (pending && !pendingLike)}
        onClick={() => {
          detach(like(runId, !liked, pageSignal), Reason.DomCallback);
        }}
      />
      <FeedbackTooltip
        label={badResponse}
        render={
          <DialogTrigger
            id={`chat-response-feedback-${runId}`}
            aria-haspopup={disliked ? undefined : "dialog"}
            render={dislikeButton}
          />
        }
      />
    </span>
  );
}
