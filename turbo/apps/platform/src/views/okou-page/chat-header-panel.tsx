import type { ReactNode } from "react";
import {
  PanelHeader,
  PanelTitle,
  PanelControls,
  PanelClose,
  PopoverClose,
} from "@okouai/ui";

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
    <PanelHeader render={<div />} className="mac-window:[app-region:no-drag]">
      <span className="flex shrink-0 text-muted-foreground">{icon}</span>
      <PanelTitle className="flex-1">{title}</PanelTitle>
      {/* Auto-focus lands on Close. The popover must receive the first Escape. */}
      <PanelControls
        close={
          <PopoverClose
            render={<PanelClose showTooltip={false} aria-label={closeLabel} />}
          />
        }
      />
    </PanelHeader>
  );
}
