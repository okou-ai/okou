import type { ReactNode } from "react";
import { Button, PopoverClose } from "@okouai/ui";
import { X } from "lucide-react";

/** Popover anchored to the chat resources trigger. */
export const CHAT_HEADER_PANEL_CLASS =
  "flex max-h-[min(600px,var(--available-height))] w-[min(440px,calc(100vw-2rem))] flex-col overflow-hidden p-0";

export function ChatHeaderPanelHeader({
  icon,
  title,
  closeLabel,
}: {
  readonly icon: ReactNode;
  readonly title: string;
  readonly closeLabel: string;
}) {
  return (
    <div className="flex shrink-0 items-center gap-2 border-b border-border/60 p-4">
      <span className="flex shrink-0 text-muted-foreground">{icon}</span>
      <h2 className="flex-1 text-sm font-medium">{title}</h2>
      <PopoverClose
        render={
          <Button
            type="button"
            variant="quiet"
            size="icon-sm"
            aria-label={closeLabel}
          />
        }
      >
        <X size={16} />
      </PopoverClose>
    </div>
  );
}
