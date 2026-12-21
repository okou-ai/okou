import { state } from "ccstate";

export function createImageModelUpgradeDialogSignals() {
  return { open$: state(false) };
}

export type ImageModelUpgradeDialogSignals = ReturnType<
  typeof createImageModelUpgradeDialogSignals
>;
