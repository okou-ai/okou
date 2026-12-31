import { refreshChannels$, watchChannels$ } from "./channel-connections.ts";
import { command } from "ccstate";
import { createElement } from "react";
import { toast } from "@okouai/ui/components/ui/sonner";
import { WorksPage } from "../../views/okou-page/works-page.tsx";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { initSlackOrg$ } from "../okou-page/slack.ts";
import { ownDiscordApprovalRoute$ } from "../okou-page/discord-oauth-approval.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import {
  detachedNavigateTo$,
  replacePathSilently$,
  replaceSearchParams$,
  searchParams$,
} from "../route.ts";
import { desktopWorkspaceMode$ } from "../okou-page/workspace-sidebar-mode.ts";
import { ROUTES } from "../route-paths.ts";
import { setupDiscordConnectPage$ } from "../okou-page/discord-connect-page.ts";
import { discordConnectParams } from "../okou-page/discord-connect-params.ts";
import { i18n } from "../../i18n/index.ts";

const initWorksRedirect$ = command(({ get, set }) => {
  const params = new URLSearchParams(get(searchParams$));
  const error = params.get("error");
  const feishuError = params.get("feishuError");
  const feishuConnected = params.get("feishu") === "connected";
  if (!error && !feishuError && !feishuConnected) {
    return;
  }
  if (error || feishuError) {
    toast.error(error ?? feishuError);
  } else if (feishuConnected) {
    toast.success(
      i18n.t(($) => {
        return $.works.feishuConnected;
      }),
    );
  }
  params.delete("error");
  params.delete("feishuError");
  params.delete("feishu");
  set(replaceSearchParams$, params);
});

export const setupWorksRoute$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const discordStatus = get(searchParams$).get("discord");
    if (
      discordStatus === "pending" ||
      discordStatus === "error" ||
      discordStatus === "connected"
    ) {
      // OAuth callbacks land in the separate authorization tab. The original
      // Works tab has no callback marker and keeps its card in place.
      set(
        replacePathSilently$,
        ROUTES.settingsDiscord,
        undefined,
        discordConnectParams(get(searchParams$), "discord"),
      );
      await set(setupDiscordConnectPage$, signal);
      return;
    }
    set(initWorksRedirect$);
    if (get(desktopWorkspaceMode$)) {
      set(detachedNavigateTo$, ROUTES.home, {
        searchParams: new URLSearchParams({ settings: "channels" }),
        replace: true,
      });
      return;
    }
    await set(setupWorksPage$, signal);
  },
);

// The standalone email connection flow also uses this surface.
export const setupWorksPage$ = command(async ({ set }, signal: AbortSignal) => {
  set(ownDiscordApprovalRoute$, signal);
  set(refreshChannels$);
  set(updatePage$, createElement(WorksPage), "sidebar");
  set(
    updateDocumentTitle$,
    i18n.t(($) => {
      return $.works.documentTitle;
    }),
  );
  set(initSlackOrg$);

  await Promise.all([
    set(hideAppSkeleton$, signal),
    set(watchChannels$, signal),
  ]);
  signal.throwIfAborted();
});
