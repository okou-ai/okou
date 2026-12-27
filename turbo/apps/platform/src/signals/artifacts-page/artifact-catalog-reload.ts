import { command, computed, state, type Command } from "ccstate";

interface ActiveLibrary {
  readonly signal: AbortSignal;
  readonly favorites: boolean;
  readonly refresh$: Command<void, [AbortSignal]>;
}

// A mutation can originate in a preview, chat or the Library itself.
// Only the current route can have a list that needs an immediate read.
const active$ = state<ActiveLibrary | null>(null);
export const setActiveLibrary$ = command(
  ({ set }, page: ActiveLibrary | null) => {
    set(active$, page);
  },
);

function createReload(favoritesOnly: boolean) {
  const reload$ = state(0);
  return {
    version$: computed((get) => {
      return get(reload$);
    }),
    reload$: command(({ get, set }) => {
      set(reload$, (value) => {
        return value + 1;
      });
      const page = get(active$);
      if (page && !page.signal.aborted && (!favoritesOnly || page.favorites)) {
        set(page.refresh$, page.signal);
      }
    }),
  };
}

const catalog = createReload(false);
const favorites = createReload(true);
export const artifactCatalogReload$ = catalog.version$;
export const artifactFavoritesReload$ = favorites.version$;
export const reloadCatalog$ = catalog.reload$;
export const reloadFavorites$ = favorites.reload$;
