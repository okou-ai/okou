import { command, computed, state } from "ccstate";
import { onRef } from "../utils.ts";

// Tools render their fullscreen button into the panel's own controls.
const controls$ = state<HTMLElement | null>(null);
export const panelControls$ = computed((get) => {
  return get(controls$);
});
export const mountPanelControls$ = onRef(
  command(({ get, set }, element: HTMLElement, signal: AbortSignal) => {
    set(controls$, element);
    signal.addEventListener(
      "abort",
      () => {
        if (get(controls$) === element) {
          set(controls$, null);
        }
      },
      { once: true },
    );
  }),
);

/** The corner sits outside each tool, but its keys still belong to the tool. */
export function inPanelControls(target: Element) {
  return target.closest("[data-panel-controls]") !== null;
}
