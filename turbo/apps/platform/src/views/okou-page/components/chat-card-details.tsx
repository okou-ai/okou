import {
  Button,
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";

/** Keep variable-length details and forms outside the transcript's fixed frame. */
export function ChatCardDetails({
  title,
  label: action,
  children,
}: {
  readonly title: string;
  /** Names the answer an action card asks for, at that card's button size. */
  readonly label?: string;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const label =
    action ??
    t(($) => {
      return $.chat.cards.viewDetails;
    });
  return (
    <Dialog>
      <DialogTrigger
        render={
          <Button
            type="button"
            variant={action ? "neutral" : "outline"}
            size={action ? "default" : "sm"}
            className="shrink-0 px-3"
            aria-label={label}
          >
            {label}
          </Button>
        }
      />
      <DialogContent
        aria-describedby={undefined}
        closeLabel={t(($) => {
          return $.settings.shared.close;
        })}
      >
        <DialogHeader className="pr-6">
          <DialogTitle className="mac-window:select-text">{title}</DialogTitle>
        </DialogHeader>
        <div className="min-w-0 space-y-4 break-words text-sm text-muted-foreground mac-window:select-text">
          {children}
        </div>
      </DialogContent>
    </Dialog>
  );
}
