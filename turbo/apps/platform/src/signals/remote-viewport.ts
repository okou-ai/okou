import { agentLauncher } from "./agent-launcher.ts";
import { command, computed, state } from "ccstate";
import { animationFrame } from "signal-timers";
import { nodePanel$ } from "./remote-node.ts";
import { standaloneAgent } from "./remote-agent.ts";
import { standaloneTerminal } from "./remote-terminal.ts";
import { inPanelControls } from "./chat-page/panel-controls.ts";
import { panelRouteParams$, toggleNodeFullscreen$ } from "./route.ts";
import { onRef } from "./utils.ts";

function createRemoteViewport(sidebar: boolean) {
  const viewers$ = computed((get) => {
    return sidebar
      ? get(nodePanel$)
      : { terminal: standaloneTerminal, agent: standaloneAgent };
  });
  const expanded$ = state(false);
  const active$ = computed((get) => {
    return sidebar
      ? get(panelRouteParams$).get("pnl_fullscreen") === "1"
      : get(expanded$);
  });
  const toggle$ = command(({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (sidebar) {
      set(toggleNodeFullscreen$);
    } else {
      set(expanded$, !get(expanded$));
    }
    // Refit only after the shell's new layout has committed. Hidden streams
    // ignore resize, and the stream lifetime is independent of this layout.
    animationFrame(
      () => {
        const panel = get(viewers$);
        if (panel) {
          set(panel.terminal.resize$);
          set(panel.agent.resize$);
        }
      },
      { signal },
    );
  });
  return {
    active$,
    toggle$,
    mount$: onRef(
      command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
        signal.addEventListener(
          "abort",
          () => {
            set(expanded$, false);
          },
          { once: true },
        );
        // Capture before Ghostty or remote desktop forwards Escape. Portaled
        // dialogs and menus own their key events outside the panel.
        element.ownerDocument.addEventListener(
          "keydown",
          (event) => {
            const panel = get(viewers$);
            if (
              event.key !== "Escape" ||
              event.isComposing ||
              event.keyCode === 229 ||
              event.defaultPrevented ||
              element.ownerDocument.fullscreenElement ||
              !get(active$) ||
              get(agentLauncher.intent$) ||
              (panel && get(panel.agent.ending$)) ||
              !(event.target instanceof Element) ||
              (!element.contains(event.target) &&
                event.target !== element.ownerDocument.body &&
                !(sidebar && inPanelControls(event.target))) ||
              event.target.closest(
                '[role="dialog"], [role="menu"], [role="listbox"]',
              )
            ) {
              return;
            }
            event.preventDefault();
            event.stopPropagation();
            set(toggle$, signal);
          },
          { capture: true, signal },
        );
      }),
    ),
  };
}

export const sidebarViewport = createRemoteViewport(true);
export const standaloneViewport = createRemoteViewport(false);
