import { command, computed, state } from "ccstate";

const params$ = state(new URLSearchParams());

/** Search and filters of the Skills list in Settings, apart from any page. */
export const settingsSkillsQuery$ = computed((get) => {
  return get(params$);
});

export const setSettingsSkillsQuery$ = command(
  ({ set }, params: URLSearchParams) => {
    set(params$, params);
  },
);

export const resetSettingsSkillsQuery$ = command(({ set }) => {
  set(params$, new URLSearchParams());
});
