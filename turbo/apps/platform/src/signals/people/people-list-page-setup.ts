import { parsePeopleListRefParams } from "@okouai/core/people-workspace";
import { command } from "ccstate";
import { createElement } from "react";

import { i18n } from "../../i18n/index.ts";
import { PeopleListPage } from "../../views/people/people-list-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { createPeopleListSignals } from "../chat-page/people-list-block.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { hash$, pathname$, searchParams$ } from "../route.ts";

export const setupPeopleListPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const params = get(searchParams$);
    const hash = get(hash$);
    const listId = parsePeopleListRefParams(params, hash);
    const pathname = get(pathname$);
    const search = params.toString();
    const href = search ? `${pathname}?${search}` : pathname;
    const signals = listId
      ? createPeopleListSignals({ listId, originalUrl: href, href }, null)
      : null;

    set(
      updatePage$,
      createElement(PeopleListPage, { key: listId ?? "missing", signals }),
      "standalone",
    );
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.people.list.badge;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
