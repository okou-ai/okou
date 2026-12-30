import type { ComponentProps } from "react";
import { PanelRight, Pin } from "lucide-react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { cn, PanelAction, PanelClose, ShortcutTooltipGroup } from "@okouai/ui";
import { GLOBAL_KEYBOARD_SHORTCUTS } from "../../lib/global-keyboard-shortcuts.ts";
import {
  chatPanelToggle$,
  toggleWorkspacePanel$,
} from "../../signals/chat-page/workspace-panel-shortcut.ts";
import { imagePreviewMode$ } from "../../signals/image-preview-mode.ts";
import {
  panelPinEnabled$,
  panelPinned$,
  togglePanelPin$,
} from "../../signals/route.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { CHAT_HEADER_OPEN_CLASS } from "./chat-header-icon-button.tsx";

export function WorkspacePanelToggle({
  pressed,
  disabled,
}: {
  readonly pressed: boolean;
  readonly disabled?: boolean;
}) {
  const { t } = useTranslation();
  const toggle = useSet(toggleWorkspacePanel$);
  const page = useGet(pageSignal$);
  const action = useGet(chatPanelToggle$);
  if (action !== (pressed ? "hide" : "show")) {
    return null;
  }
  const shortcut = GLOBAL_KEYBOARD_SHORTCUTS.toggleWorkspacePanel;
  return (
    <ShortcutTooltipGroup
      items={[
        {
          shortcut: shortcut.binding,
          trigger: (
            <PanelAction
              showTooltip={false}
              aria-label={t(($) => {
                return $.appShell.shortcutHelp.shortcuts.togglePanel;
              })}
              aria-pressed={pressed}
              aria-keyshortcuts={shortcut.ariaKeyShortcuts}
              className={cn(
                CHAT_HEADER_OPEN_CLASS,
                "shrink-0 aria-pressed:hover:bg-primary/15",
              )}
              iconSize="md"
              disabled={disabled}
              focusableWhenDisabled
              onClick={() => {
                detach(toggle(page), Reason.DomCallback);
              }}
            >
              <PanelRight />
            </PanelAction>
          ),
        },
      ]}
    />
  );
}

export function WorkspacePanelPin({
  disabled,
}: {
  readonly disabled?: boolean;
}) {
  const { t } = useTranslation();
  const enabled = useGet(panelPinEnabled$);
  const pinned = useGet(panelPinned$);
  const toggle = useSet(togglePanelPin$);
  if (!enabled) {
    return null;
  }
  return (
    <PanelAction
      aria-label={t(($) => {
        return $.appShell.keepPanelOpen;
      })}
      aria-pressed={pinned}
      className={CHAT_HEADER_OPEN_CLASS}
      disabled={disabled}
      onClick={() => {
        toggle();
      }}
    >
      <Pin fill={pinned ? "currentColor" : "none"} />
    </PanelAction>
  );
}

// Image previews also reuse the panel header inside a dismissible dialog.
export function WorkspacePanelClose({
  image,
  ...props
}: ComponentProps<typeof PanelClose> & { readonly image?: boolean }) {
  const action = useGet(chatPanelToggle$);
  const preview = useGet(imagePreviewMode$);
  if (image && preview === "dialog") {
    return <PanelClose {...props} />;
  }
  return (
    <>
      <WorkspacePanelPin disabled={props.disabled} />
      {action ? (
        <WorkspacePanelToggle pressed disabled={props.disabled} />
      ) : (
        <PanelClose {...props} />
      )}
    </>
  );
}
