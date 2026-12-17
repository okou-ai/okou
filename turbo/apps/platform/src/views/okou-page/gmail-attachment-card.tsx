import type { Computed } from "ccstate";
import { useGet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Button } from "@okouai/ui";
import { Paperclip } from "lucide-react";
import { ChatNoticeCard } from "./components/chat-notice-card.tsx";
export function GmailAttachmentCard({
  input$,
}: {
  input$: Computed<HTMLInputElement | null>;
}) {
  const { t } = useTranslation();
  const input = useGet(input$);
  return (
    <ChatNoticeCard className="flex min-w-0 flex-col justify-between gap-3 p-3 text-left @[640px]:flex-row @[640px]:items-center">
      <div className="flex min-w-0 items-center gap-3">
        <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-lg border border-border/70 bg-muted/40">
          <Paperclip size={20} aria-hidden="true" />
        </div>
        <div className="min-w-0">
          <div className="truncate text-[0.9375rem] font-medium leading-6 text-foreground">
            {t(($) => {
              return $.chat.gmailAttachment.title;
            })}
          </div>
          <div className="line-clamp-2 text-sm leading-5 text-muted-foreground">
            {t(($) => {
              return $.chat.gmailAttachment.hint;
            })}
          </div>
        </div>
      </div>
      <Button
        type="button"
        className="h-9 w-full shrink-0 bg-foreground text-background hover:bg-foreground-hover active:bg-foreground-pressed @[640px]:w-auto"
        disabled={!input}
        onClick={() => {
          input?.click();
        }}
      >
        {t(($) => {
          return $.chat.gmailAttachment.pick;
        })}
      </Button>
    </ChatNoticeCard>
  );
}
