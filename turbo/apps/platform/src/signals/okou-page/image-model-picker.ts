import { command, state } from "ccstate";
import { onRef } from "../utils.ts";

export function createImageModelUpgradeDialogSignals() {
  const open$ = state(false);
  const trigger$ = state<HTMLButtonElement | null>(null);
  const bindTrigger$ = onRef(
    command(({ set }, trigger: HTMLButtonElement, signal: AbortSignal) => {
      set(trigger$, trigger);
      signal.addEventListener("abort", () => {
        set(trigger$, null);
        set(open$, false);
      });
    }),
  );
  const finalFocus$ = command(({ get }) => {
    return get(trigger$);
  });
  return { open$, bindTrigger$, finalFocus$ };
}

export type ImageModelUpgradeDialogSignals = ReturnType<
  typeof createImageModelUpgradeDialogSignals
>;
