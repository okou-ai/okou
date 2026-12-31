import {
  localFavorites$,
  reconcileDirectory$,
} from "./artifacts-page/owned-artifacts.ts";
import { reloadFavorites$ } from "./artifacts-page/artifact-catalog-reload.ts";
import { command, computed, state } from "ccstate";
import { artifactFavoritesContract } from "@okouai/api-contracts/client/artifact-favorites";
import { TEXT_TOAST_ACTION, toast } from "@okouai/ui/components/ui/sonner";

import { accept } from "../lib/accept.ts";
import { i18n } from "../i18n/index.ts";
import { apiClient$ } from "./api-client.ts";
import { authenticatedSessionKey$ } from "./auth.ts";
import { navigateTo$ } from "./route.ts";
import { ROUTES } from "./route-paths.ts";
import { onDomEventFn, resetSignal } from "./utils.ts";

export const artifactFavoritesEnabled$ = computed((get) => {
  return Boolean(get(authenticatedSessionKey$));
});

export const changeArtifactFavorite$ = command(
  async (
    { get, set },
    artifactId: string,
    favorited: boolean,
    rootSignal: AbortSignal,
    signal: AbortSignal,
  ): Promise<boolean> => {
    const owner = get(authenticatedSessionKey$);
    signal.throwIfAborted();
    if (!owner) {
      return false;
    }
    const client = get(apiClient$)(artifactFavoritesContract);
    if (favorited) {
      await accept(
        client.create({ body: { artifactId }, fetchOptions: { signal } }),
        [200],
        signal,
      );
    } else {
      await accept(
        client.remove({ params: { artifactId }, fetchOptions: { signal } }),
        [200],
        signal,
      );
    }
    if (owner !== get(authenticatedSessionKey$)) {
      return false;
    }
    set(reconcileDirectory$);
    set(reloadFavorites$);
    toast.success(
      i18n.t(($) => {
        return favorited
          ? $.artifacts.favorites.added
          : $.artifacts.favorites.removed;
      }),
      favorited
        ? {
            ...TEXT_TOAST_ACTION,
            action: {
              label: i18n.t(($) => {
                return $.artifacts.favorites.view;
              }),
              onClick: onDomEventFn(async () => {
                if (
                  owner === get(authenticatedSessionKey$) &&
                  !rootSignal.aborted
                ) {
                  await set(
                    navigateTo$,
                    ROUTES.artifacts,
                    {
                      searchParams: new URLSearchParams({
                        collection: "favorites",
                      }),
                    },
                    rootSignal,
                  );
                }
              }),
            },
          }
        : undefined,
    );
    return true;
  },
);

export interface ArtifactFavoriteTarget {
  readonly artifactId: string;
  readonly favorited: boolean;
}

export const emptyArtifactFavoriteTarget$ = computed(() => {
  return Promise.resolve<ArtifactFavoriteTarget | null>(null);
});

export type ArtifactFavoriteSource =
  { readonly url: string } | { readonly artifactId: string };

function createArtifactFavoriteScope() {
  const selected$ = state<{
    readonly source: ArtifactFavoriteSource;
    readonly owner: string;
  } | null>(null);
  const source$ = computed((get) => {
    const selected = get(selected$);
    return selected && selected.owner === get(authenticatedSessionKey$)
      ? selected.source
      : null;
  });
  const confirmed$ = state<ArtifactFavoriteTarget | null>(null);
  const target$ = computed(async (get) => {
    const source = get(source$);
    if (!source) {
      return null;
    }
    if ("artifactId" in source) {
      const favorites = await get(localFavorites$);
      if (favorites) {
        return {
          artifactId: source.artifactId,
          favorited: favorites.has(source.artifactId),
        };
      }
    }
    const confirmed = get(confirmed$);
    if (confirmed) {
      return confirmed;
    }
    const client = get(apiClient$)(artifactFavoritesContract);
    if ("artifactId" in source) {
      const { artifactId } = source;
      const result = await accept(
        client.status({
          query: { artifactIds: artifactId },
        }),
        [200],
      );
      return {
        artifactId,
        favorited: result.body.favorites[artifactId] === true,
      };
    }
    const result = await accept(
      client.resolve({
        query: { url: source.url },
      }),
      [200, 400, 401, 403, 404],
    );
    return result.status === 200 ? result.body : null;
  });
  const reset$ = resetSignal();
  return {
    source$,
    target$,
    toggle$: command(
      async (
        { get, set },
        target: ArtifactFavoriteTarget,
        rootSignal: AbortSignal,
        signal: AbortSignal,
      ) => {
        const selected = get(selected$);
        if (selected) {
          signal.throwIfAborted();
          const changed = await set(
            changeArtifactFavorite$,
            target.artifactId,
            !target.favorited,
            rootSignal,
            signal,
          );
          if (changed && selected === get(selected$)) {
            set(confirmed$, { ...target, favorited: !target.favorited });
          }
        }
      },
    ),
    select$: command(
      (
        { get, set },
        source: ArtifactFavoriteSource | null,
        parentSignal: AbortSignal,
      ) => {
        const signal = set(reset$, parentSignal);
        const owner = get(authenticatedSessionKey$);
        const selected = source && owner ? { source, owner } : null;
        set(confirmed$, null);
        set(selected$, selected);
        signal.addEventListener(
          "abort",
          () => {
            set(selected$, null);
          },
          { once: true },
        );
      },
    ),
  };
}

// Only the selected preview owns a resolver; there is no URL or card cache.
const scopes = Object.freeze({
  dialog: createArtifactFavoriteScope(),
  sidebar: createArtifactFavoriteScope(),
  page: createArtifactFavoriteScope(),
});
export function artifactFavoriteScope(surface: keyof typeof scopes) {
  return scopes[surface];
}

export const toggleFavoriteFromMenu$ = command(
  async (
    { set },
    { artifactId, favorited }: ArtifactFavoriteTarget,
    rootSignal: AbortSignal,
    signal: AbortSignal,
  ) => {
    signal.throwIfAborted();
    await set(
      changeArtifactFavorite$,
      artifactId,
      !favorited,
      rootSignal,
      signal,
    );
  },
);
