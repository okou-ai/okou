import { command, computed, state } from "ccstate";
import { pageVersion$ } from "./page-signal.ts";

type UrlChanges = Readonly<Record<string, string>>;
const NO_CHANGES: UrlChanges = Object.freeze({});
const pageChanges$ = state<{
  readonly pageVersion: number;
  readonly changes: UrlChanges;
} | null>(null);

export const hostedSiteUrlChanges$ = computed((get) => {
  const page = get(pageChanges$);
  return page?.pageVersion === get(pageVersion$) ? page.changes : NO_CHANGES;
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
  ({ get, set }, previousUrl: string, nextUrl: string) => {
    const previous = new URL(previousUrl).origin;
    const next = new URL(nextUrl).origin;
    const changes = get(hostedSiteUrlChanges$);
    set(pageChanges$, {
      pageVersion: get(pageVersion$),
      changes: {
        ...Object.fromEntries(
          Object.entries(changes).map(([source, target]) => {
            return [source, target === previous ? next : target];
          }),
        ),
        [previous]: next,
      },
    });
  },
);
