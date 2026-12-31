import { panelFullscreen$ } from "../../signals/chat-page/panel-tabs.ts";
import { PanelTabs } from "./panel-tabs.tsx";
import type { ComponentProps } from "react";
import { PanelRight } from "lucide-react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { cn, PanelAction, PanelClose, ShortcutTooltipGroup } from "@okouai/ui";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";
import {
  chatPanelToggle$,
  toggleWorkspacePanel$,
} from "../../signals/chat-page/workspace-panel-shortcut.ts";
import { imagePreviewMode$ } from "../../signals/image-preview-mode.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { CHAT_HEADER_OPEN_CLASS } from "./chat-header-icon-button.tsx";

export function WorkspacePanelToggle({
  pressed,
}: {
  readonly pressed: boolean;
}) {
  const shortcuts = useGet(shortcuts$);
  const { t } = useTranslation();
  const toggle = useSet(toggleWorkspacePanel$);
  const signal = useViewSignal();
  const action = useGet(chatPanelToggle$);
  if (action !== (pressed ? "hide" : "show")) {
    return null;
  }
  const shortcut = shortcuts.toggleWorkspacePanel;
  return (
    <>
      <PanelTabs menu />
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
                onClick={() => {
                  detach(toggle(signal), Reason.DomCallback);
                }}
              >
                <PanelRight />
              </PanelAction>
            ),
          },
        ]}
      />
    </>
  );
}

// Image previews also reuse the panel header inside a dismissible dialog.
export function WorkspacePanelClose({
  image,
  ...props
}: ComponentProps<typeof PanelClose> & { readonly image?: boolean }) {
  const action = useGet(chatPanelToggle$);
  const preview = useGet(imagePreviewMode$);
  const fullscreen = useGet(panelFullscreen$);
  if (!action || (image && preview === "dialog")) {
    return <PanelClose {...props} />;
  }
  if (fullscreen) {
    return <WorkspacePanelToggle pressed />;
  }
  // The workspace anchors the controls independently of each tool's header.
  return (
    <span
      aria-hidden
      className="w-17 shrink-0 group-has-[[data-panel-rail]]/panel-frame:w-5"
    />
  );
}
