import { command, computed, state } from "ccstate";

export function createImageModelUpgradeDialogSignals() {
  const open$ = state(false);
  return {
    open$: computed((get) => {
      return get(open$);
    }),
    setOpen$: command(({ set }, open: boolean) => {
      set(open$, open);
    }),
  };
}

export type ImageModelUpgradeDialogSignals = ReturnType<
  typeof createImageModelUpgradeDialogSignals
>;
