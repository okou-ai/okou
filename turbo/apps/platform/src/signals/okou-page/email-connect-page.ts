import { command } from "ccstate";
import { createElement } from "react";
import { EmailConnectPage } from "../../views/okou-page/email-connect-page.tsx";
import { updatePage$ } from "../react-router.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { i18n } from "../../i18n/index.ts";
import {
  watchEmailConnection$,
  emailConnectParams$,
  emailLinkStatus$,
  setEmailConnectDialogOpen$,
} from "./email.ts";
import { replacePathSilently$ } from "../route.ts";
import { ROUTES } from "../route-paths.ts";
import { setupWorksPage$ } from "../works-page/works-page-setup.ts";

export const setupEmailConnectPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    signal.throwIfAborted();
    if (get(emailConnectParams$) === null) {
      set(replacePathSilently$, ROUTES.works);
      await set(setupWorksPage$, signal);
      const status = await get(emailLinkStatus$);
      signal.throwIfAborted();
      set(setEmailConnectDialogOpen$, status.configured);
      return;
    }
    set(updatePage$, createElement(EmailConnectPage));
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.works.email.title;
      }),
    );
    set(watchEmailConnection$, signal);
    await set(hideAppSkeleton$, signal);
    signal.throwIfAborted();
  },
);
