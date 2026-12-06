import { command, computed, state } from "ccstate";

export interface ContextSkillsUiState {
  readonly expanded: boolean;
  readonly filter: string;
}

function defaultContextSkillsUiState(): ContextSkillsUiState {
  return {
    expanded: false,
    filter: "",
  };
}

const internalContextSkillsUi$ = state<
  Readonly<Record<string, ContextSkillsUiState>>
>({});

export const contextSkillsUiByRunId$ = computed((get) => {
  return get(internalContextSkillsUi$);
});

export const toggleContextSkillsExpanded$ = command(
  ({ get, set }, runId: string) => {
    const current = get(internalContextSkillsUi$);
    const entry = current[runId] ?? defaultContextSkillsUiState();
    set(internalContextSkillsUi$, {
      ...current,
      [runId]: { ...entry, expanded: !entry.expanded },
    });
  },
);

export const setContextSkillsFilter$ = command(
  ({ get, set }, runId: string, filter: string) => {
    const current = get(internalContextSkillsUi$);
    const entry = current[runId] ?? defaultContextSkillsUiState();
    set(internalContextSkillsUi$, {
      ...current,
      [runId]: { ...entry, filter },
    });
  },
);
