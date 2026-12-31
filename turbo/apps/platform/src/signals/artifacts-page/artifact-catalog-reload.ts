import { command, computed, state } from "ccstate";

const reload$ = state(0);
export const artifactCatalogReload$ = computed((get) => {
  return get(reload$);
});
export const reloadCatalog$ = command(({ set }) => {
  set(reload$, (value) => {
    return value + 1;
  });
});
