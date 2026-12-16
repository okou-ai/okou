import { parsePeopleFormRefParams } from "@okouai/core/people-workspace";
import { command } from "ccstate";
import { createElement } from "react";

import { i18n } from "../../i18n/index.ts";
import { PeopleFormPage } from "../../views/people/people-form-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { createPeopleFormSignals } from "../chat-page/people-form-block.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { hash$, pathname$, searchParams$ } from "../route.ts";

export const setupPeopleFormPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const params = get(searchParams$);
    const hash = get(hash$);
    const formId = parsePeopleFormRefParams(params, hash);
    const pathname = get(pathname$);
    const search = params.toString();
    const href = search ? `${pathname}?${search}` : pathname;
    const signals = formId
      ? createPeopleFormSignals({ formId, originalUrl: href, href })
      : null;

    set(
      updatePage$,
      createElement(PeopleFormPage, { key: formId ?? "missing", signals }),
      "standalone",
    );
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.people.form.badge;
      }),
    );
    await set(hideAppSkeleton$, signal);
  },
);
