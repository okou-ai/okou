import { sidebarRouter } from "../../signals/route.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { ArrowUp, ArrowDown } from "lucide-react";
import { DropdownMenuItem } from "@okouai/ui";
import {
  pinnedThreadReorderEnabled$,
  stepPinnedThread$,
} from "../../signals/chat-page/chat-thread-pin-order.ts";
import type { SidebarChatThreadItemSignals } from "../../signals/chat-page/sidebar-chat-thread-item.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";
import { ChatThreadMenuShortcut } from "./chat-thread-menu-shortcut.tsx";

export function ThreadPinMoveMenuItems({
  signals,
}: {
  signals: SidebarChatThreadItemSignals;
}) {
  const shortcuts = useGet(shortcuts$);
  const { t } = useTranslation();
  const enabled = useGet(pinnedThreadReorderEnabled$);
  const pinned = useGet(signals.pinned$);
  const move = useSet(stepPinnedThread$);
  const pageSignal = useGet(pageSignal$);
  const signal = sidebarRouter.useSignal() ?? pageSignal;
  if (!enabled || !pinned) {
    return null;
  }
  const upLabel = t(($) => {
    return $.chat.sidebar.movePinUp;
  });
  const downLabel = t(($) => {
    return $.chat.sidebar.movePinDown;
  });
  return (
    <>
      <DropdownMenuItem
        aria-label={upLabel}
        aria-keyshortcuts={shortcuts.moveChatPinUp.ariaKeyShortcuts}
        onClick={() => {
          return detach(move(signals.threadId, -1, signal), Reason.DomCallback);
        }}
      >
        <ArrowUp size={16} />
        {upLabel}
        <ChatThreadMenuShortcut shortcut={shortcuts.moveChatPinUp.binding} />
      </DropdownMenuItem>
      <DropdownMenuItem
        aria-label={downLabel}
        aria-keyshortcuts={shortcuts.moveChatPinDown.ariaKeyShortcuts}
        onClick={() => {
          return detach(move(signals.threadId, 1, signal), Reason.DomCallback);
        }}
      >
        <ArrowDown size={16} />
        {downLabel}
        <ChatThreadMenuShortcut shortcut={shortcuts.moveChatPinDown.binding} />
      </DropdownMenuItem>
    </>
  );
}
