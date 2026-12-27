import { feishuPlatform$ } from "./feishu.ts";
import { command } from "ccstate";
import { createElement } from "react";
import { feishuOauthContract } from "@okouai/api-contracts/client/feishu-oauth";

import { accept } from "../../lib/accept.ts";
import { i18n } from "../../i18n/index.ts";
import { FeishuOAuthCallbackPage } from "../../views/okou-page/feishu-oauth-callback-page.tsx";
import { apiClient$ } from "../api-client.ts";
import { hideAppSkeleton$ } from "../app-skeleton.ts";
import { updateDocumentTitle$ } from "../document-title.ts";
import { updatePage$ } from "../react-router.ts";
import { setupConnectorOAuthReturnPage$ } from "../connectors-page/connector-callback-page-setup.ts";
import {
  stageConnectorReturn$,
  takeConnectorProviderQuery$,
} from "../connectors-page/connector-oauth-continuation.ts";
import { ROUTES } from "../route-paths.ts";
import { replacePathSilently$, searchParams$ } from "../route.ts";

function searchParam(
  searchParams: URLSearchParams,
  name: string,
): string | undefined {
  return searchParams.get(name) ?? undefined;
}

export const setupFeishuOAuthCallbackPage$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const searchParams = set(takeConnectorProviderQuery$) ?? get(searchParams$);
    set(updatePage$, createElement(FeishuOAuthCallbackPage));
    set(
      updateDocumentTitle$,
      i18n.t(($) => {
        return $.connectors.providerConnect[get(feishuPlatform$)].connectTitle;
      }),
    );
    await set(hideAppSkeleton$, signal);

    // Dedicated installation callbacks carry signed state. Only managed
    // connector starts use the opaque connector state and issue a receipt.
    if (
      searchParams.has("state") &&
      !searchParams.get("state")?.includes(".")
    ) {
      const status = await set(
        stageConnectorReturn$,
        { kind: "custom" },
        Object.fromEntries(searchParams),
        signal,
      );
      if (status !== "feishu-installation") {
        set(replacePathSilently$, ROUTES.connectorOAuthReturn);
        await set(setupConnectorOAuthReturnPage$, signal);
        return;
      }
    }
    const client = get(apiClient$)(feishuOauthContract, {
      apiBase: "api",
    });
    const result = await accept(
      client.callback({
        query: {
          code: searchParam(searchParams, "code"),
          error: searchParam(searchParams, "error"),
          error_description: searchParam(searchParams, "error_description"),
          responseMode: "json",
          state: searchParam(searchParams, "state"),
        },
        fetchOptions: { signal },
      }),
      [200],
    );
    signal.throwIfAborted();
    window.location.assign(result.body.redirectUrl);
  },
);
