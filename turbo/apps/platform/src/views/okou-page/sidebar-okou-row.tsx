import { SidebarRow } from "./sidebar-list.tsx";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Edit, HandHeart } from "lucide-react";
import { cn, getShortcutLabel } from "@okouai/ui";
import {
  activeRoute$,
  agentChatPageActive$,
} from "../../signals/active-route.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";
import {
  forYouSummary$,
  prepareForYouVisit$,
} from "../../signals/okou-page/for-you-sources.ts";
import {
  ChatThreadStateIndicator,
  ChatThreadStateText,
} from "./sidebar-shared.tsx";

const SHORTCUT_HINT =
  "shrink-0 whitespace-nowrap pl-2 font-sans text-xs text-nav-copy-muted";

function ShortcutHint({
  label,
  className,
}: {
  label: string;
  className: string;
}) {
  return (
    <kbd aria-hidden="true" className={cn(SHORTCUT_HINT, className)}>
      {label}
    </kbd>
  );
}

function RestingShortcutHint({ label }: { label: string | null }) {
  return label === null ? null : (
    <ShortcutHint
      label={label}
      className="md:[@media(hover:hover)_and_(pointer:fine)]:opacity-0 group-hover/okou-row:opacity-100 group-focus-visible/okou-row:opacity-100"
    />
  );
}

/** New chat leads the conversation list; suggestions have their own entry. */
export function OkouChatListRow() {
  const shortcuts = useGet(shortcuts$);
  const active = useGet(agentChatPageActive$);
  const { t } = useTranslation();

  const newChat = shortcuts.newChat;
  const shortcutLabel = getShortcutLabel(newChat.binding);
  return (
    <SidebarRow
      selected={active}
      pathname={ROUTES.home}
      aria-current={active ? "page" : undefined}
      aria-keyshortcuts={newChat.ariaKeyShortcuts}
      className="group/okou-row"
      icon={<Edit aria-hidden className="size-4 shrink-0 opacity-70" />}
    >
      <span className="min-w-0 flex-1 truncate">
        {t(($) => {
          return $.chat.newChat;
        })}
      </span>
      {shortcutLabel && <RestingShortcutHint label={shortcutLabel} />}
    </SidebarRow>
  );
}

export function ForYouChatListRow({
  touch = false,
}: {
  readonly touch?: boolean;
}) {
  const { t } = useTranslation();
  const active = useGet(activeRoute$) === "forYou";
  const summary = useLastLoadable(forYouSummary$);
  const prepare = useSet(prepareForYouVisit$);
  const unread = summary.state === "hasData" && summary.data.hasUnread;
  return (
    <SidebarRow
      selected={active}
      pathname={ROUTES.forYou}
      beforeNavigate={() => {
        prepare(
          summary.state === "hasData"
            ? summary.data
            : summary.state === "hasError"
              ? "failed"
              : undefined,
        );
      }}
      aria-current={active ? "page" : undefined}
      className={cn(unread && "font-medium", touch && "min-h-11 px-3")}
      icon={
        <HandHeart
          aria-hidden
          className="size-4 shrink-0 text-nav-copy-muted"
        />
      }
    >
      <span className="min-w-0 flex-1 truncate">
        {t(($) => {
          return $.chat.agentSuggestions.forYou.title;
        })}
      </span>
      <ForYouUnreadIndicator unread={unread} />
    </SidebarRow>
  );
}

function ForYouUnreadIndicator({ unread }: { readonly unread: boolean }) {
  return (
    <span className="flex size-4 shrink-0 items-center justify-center">
      {unread && (
        <>
          <ChatThreadStateIndicator state="unread" rowIndex={0} />
          <ChatThreadStateText state="unread" />
        </>
      )}
    </span>
  );
}
