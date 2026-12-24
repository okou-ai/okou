import { state } from "ccstate";

// ccstate/no-state-return legacy 2026-12-24 -- TODO remove writable State at return.open$
export function createImageModelUpgradeDialogSignals() {
  return { open$: state(false) };
}

export type ImageModelUpgradeDialogSignals = ReturnType<
  typeof createImageModelUpgradeDialogSignals
>;
