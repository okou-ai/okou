import { command, computed, state } from "ccstate";

import { onAttachmentReleased$ } from "./attachment-lifetime.ts";

type UrlChanges = Readonly<Record<string, string>>;
const NO_CHANGES: UrlChanges = Object.freeze({});
const changes$ = state<UrlChanges>(NO_CHANGES);
export const hostedSiteUrlChanges$ = computed((get) => {
  return get(changes$);
});

export function currentHostedSiteUrl(url: string, changes: UrlChanges): string {
  const parsed = new URL(url, location.origin);
  const target = changes[parsed.origin];
  if (!target) {
    return url;
  }
  const renamed = new URL(target);
  renamed.pathname = parsed.pathname;
  renamed.search = parsed.search;
  renamed.hash = parsed.hash;
  return renamed.href;
}

export const recordHostedSiteUrlChange$ = command(
  ({ get, set }, previousUrl: string, nextUrl: string, signal: AbortSignal) => {
    const previous = new URL(previousUrl).origin;
    const next = new URL(nextUrl).origin;
    const changes = get(hostedSiteUrlChanges$);
    const updated = {
      ...Object.fromEntries(
        Object.entries(changes).map(([source, target]) => {
          return [source, target === previous ? next : target];
        }),
      ),
      [previous]: next,
    };
    set(changes$, updated);
    set(
      onAttachmentReleased$,
      () => {
        if (get(changes$) === updated) {
          set(changes$, NO_CHANGES);
        }
      },
      signal,
    );
  },
);
