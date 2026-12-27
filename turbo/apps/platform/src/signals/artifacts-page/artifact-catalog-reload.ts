import { command, computed, state } from "ccstate";

function createReload() {
  const reload$ = state(0);
  return {
    version$: computed((get) => {
      return get(reload$);
    }),
    reload$: command(({ set }) => {
      set(reload$, (value) => {
        return value + 1;
      });
    }),
  };
}

const catalog = createReload();
const favorites = createReload();
export const artifactCatalogReload$ = catalog.version$;
export const artifactFavoritesReload$ = favorites.version$;
export const reloadCatalog$ = catalog.reload$;
export const reloadFavorites$ = favorites.reload$;
