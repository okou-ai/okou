import { command } from "ccstate";
import { shortcuts$ } from "../okou-page/settings/user-preferences.ts";
import { setupGlobalShortcut } from "../../lib/setup-global-shortcut.ts";
import { listShortcutOwner } from "../../lib/list-shortcut-owner.ts";
import { shouldHandleShortcutPress } from "../okou-page/nav.ts";
import { selectedProjectId$ } from "./project-navigation.ts";
import { projectReorderEnabled$, stepProject$ } from "./project-order.ts";
import { projects$ } from "./projects.ts";

export const setupProjectOrderShortcuts$ = command(
  ({ get, set }, signal: AbortSignal) => {
    const targetProjectId = (event: KeyboardEvent) => {
      const owner = listShortcutOwner(event.target);
      return owner
        ? owner.kind === "project"
          ? owner.projectId
          : null
        : get(selectedProjectId$);
    };
    const shouldHandle = (event: KeyboardEvent) => {
      if (!shouldHandleShortcutPress(event) || !get(projectReorderEnabled$)) {
        return false;
      }
      // An unrelated menu retains its own keys, even on a Project page.
      if (
        document.querySelector('[role="menu"]') &&
        !(
          event.target instanceof Element &&
          event.target.closest("[data-project-menu-content-id]")
        )
      ) {
        return false;
      }
      const id = targetProjectId(event);
      return (
        id !== null &&
        get(projects$).some((project) => {
          return project.id === id;
        })
      );
    };
    const move = async (event: KeyboardEvent, direction: -1 | 1) => {
      const id = targetProjectId(event);
      if (id) {
        // Moving a row no longer moves its portaled menu. Keep keyboard
        // focus with the project that moved, even if the item stays enabled.
        if (event.target instanceof Element) {
          const triggerId = event.target
            .closest("[data-project-menu-content-id]")
            ?.getAttribute("aria-labelledby");
          if (triggerId) {
            document.getElementById(triggerId)?.focus();
          }
        }
        await set(stepProject$, id, direction, signal);
      }
    };
    setupGlobalShortcut(
      {
        moveChatPinUp: {
          allowInEditableTarget: true,
          shouldHandle,
          run: (event) => {
            return move(event, -1);
          },
        },
        moveChatPinDown: {
          allowInEditableTarget: true,
          shouldHandle,
          run: (event) => {
            return move(event, 1);
          },
        },
      },
      signal,
      {
        shortcuts: () => {
          return get(shortcuts$);
        },
      },
    );
  },
);
