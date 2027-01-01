import { panelControls$ } from "../../signals/chat-page/panel-controls.ts";
import { PanelTabs } from "./panel-tabs.tsx";
import type { ComponentProps } from "react";
import { PanelRight } from "lucide-react";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  cn,
  PanelAction,
  PanelClose,
  PanelControlPortal,
  ShortcutTooltipGroup,
} from "@okouai/ui";
import { shortcuts$ } from "../../signals/okou-page/settings/user-preferences.ts";
import {
  chatPanelToggle$,
  toggleWorkspacePanel$,
} from "../../signals/chat-page/workspace-panel-shortcut.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";
import { CHAT_HEADER_OPEN_CLASS } from "./chat-header-icon-button.tsx";
import { SidebarFullscreenAction } from "./sidebar-fullscreen-action.tsx";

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
      {!pressed && <PanelTabs />}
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

/** Each tool decides whether it can fill the window. The panel places the button. */
export function WorkspacePanelFullscreen(
  props: ComponentProps<typeof SidebarFullscreenAction>,
) {
  const controls = useGet(panelControls$);
  const shortcuts = useGet(shortcuts$);
  return (
    <PanelControlPortal container={controls}>
      <SidebarFullscreenAction
        shortcut={shortcuts.togglePanelFullscreen}
        {...props}
      />
    </PanelControlPortal>
  );
}

export function WorkspacePanelClose(props: ComponentProps<typeof PanelClose>) {
  const action = useGet(chatPanelToggle$);
  if (!action) {
    return <PanelClose {...props} />;
  }
  // PanelWindowControls sits over a tool's header until a tab row takes it.
  return (
    <span
      aria-hidden
      className="w-17 shrink-0 group-not-has-[[data-slot=panel-fullscreen]]/panel-frame:w-8 group-has-[[data-panel-tab-menu]]/panel-frame:w-26 group-has-[[data-panel-tab-row]]/panel-frame:hidden"
    />
  );
}
