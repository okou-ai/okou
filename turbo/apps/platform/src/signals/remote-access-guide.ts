import { command, computed, state } from "ccstate";

const tab$ = state<"start" | "reference">("start");
export const remoteAccessGuideTab$ = computed((get) => {
  return get(tab$);
});
export const selectRemoteAccessGuideTab$ = command(
  ({ set }, tab: "start" | "reference") => {
    return set(tab$, tab);
  },
);
