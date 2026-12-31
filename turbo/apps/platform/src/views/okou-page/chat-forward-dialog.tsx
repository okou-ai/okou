import type { ChatThreadFeedbackSignals } from "../../signals/chat-page/chat-thread-feedback.ts";
import { ArrowUpRight, GitFork, Loader2 } from "lucide-react";
import { useGet, useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
} from "@okouai/ui";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import { ChatComposer } from "./composer.tsx";

function ForwardComposerSurface({
  composer,
}: {
  readonly composer: ComposerSignals;
}) {
  return (
    <div className="w-full min-w-0" data-chat-composer>
      <ChatComposer signals={composer} showPendingItems={false} />
    </div>
  );
}

export function ChatForwardDialog({
  feedback,
  onDismiss,
}: {
  readonly feedback: ChatThreadFeedbackSignals;
  readonly onDismiss: () => void;
}) {
  const { t } = useTranslation();

  const selection = useGet(feedback.forwardSelection$);
  const fork = selection && "forkEventId" in selection ? selection : null;
  const prepared = useLoadable(feedback.forwardComposer$);
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          onDismiss();
        }
      }}
    >
      <DialogContent
        smMaxWidth="xl"
        contentClassName="grid-cols-[minmax(0,1fr)]"
      >
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.chat.forward.title;
            })}
          </DialogTitle>
          <DialogDescription className={fork ? undefined : "sr-only"}>
            {fork ? (
              <Link
                pathname={ROUTES.chat}
                options={{
                  pathParams: { threadId: fork.threadId },
                  hash: `event-${fork.forkEventId}`,
                }}
                target="_blank"
                rel="noopener noreferrer"
                className="inline-flex max-w-full items-center gap-1.5 hover:text-foreground"
              >
                <GitFork size={16} className="shrink-0" />
                <span className="truncate">
                  {t(
                    ($) => {
                      return $.chat.fork.from;
                    },
                    { title: fork.titleSnapshot },
                  )}
                </span>
                <ArrowUpRight size={14} className="shrink-0" />
              </Link>
            ) : (
              t(($) => {
                return $.chat.fork.description;
              })
            )}
          </DialogDescription>
        </DialogHeader>
        {prepared.state === "hasData" && prepared.data ? (
          <ForwardComposerSurface composer={prepared.data} />
        ) : prepared.state === "hasError" ? (
          <p role="alert" className="text-sm text-muted-foreground">
            {prepared.error instanceof Error
              ? prepared.error.message
              : t(($) => {
                  return $.global.errors.requestFailed;
                })}
          </p>
        ) : (
          <div className="flex min-h-40 items-center justify-center text-muted-foreground">
            <Loader2 size={16} className="animate-spin" aria-hidden />
          </div>
        )}
      </DialogContent>
    </Dialog>
  );
}
