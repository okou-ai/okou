import { command, computed, state } from "ccstate";
import { pageVersion$ } from "../page-signal.ts";
const dialog$ = computed((get) => {
  get(pageVersion$);
  return state<string | null>(null);
});
export const gitDialogId$ = computed((get) => {
  return get(get(dialog$));
});
export const showGitDialog$ = command(({ get, set }, id: string | null) => {
  return set(get(dialog$), id);
});
