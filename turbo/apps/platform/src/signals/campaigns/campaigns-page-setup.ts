import { command } from "ccstate";
import { createElement } from "react";

import { i18n } from "../../i18n/index.ts";
import { CampaignsPage } from "../../views/campaigns-page/campaigns-page.tsx";
import { NotFoundPage } from "../../views/not-found-page.tsx";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { searchParams$ } from "../route.ts";
import {
  initializeCampaignsRoute$,
  reloadCampaigns$,
} from "./campaigns-page.ts";
import { peopleCampaignEnabled$ } from "./people-campaign-enabled.ts";

export const setupCampaignsPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const enabled = await get(peopleCampaignEnabled$);
    signal.throwIfAborted();
    if (enabled) {
      set(initializeCampaignsRoute$, new URLSearchParams(get(searchParams$)));
      set(reloadCampaigns$);
      set(updatePage$, createElement(CampaignsPage), "sidebar");
      set(
        updateDocumentTitle$,
        i18n.t(($) => {
          return $.campaigns.title;
        }),
      );
    } else {
      set(updatePage$, createElement(NotFoundPage), "sidebar");
    }
    await set(hideAppSkeleton$, signal);
  },
);
