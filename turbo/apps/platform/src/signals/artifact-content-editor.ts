import { command } from "ccstate";
import { createElement } from "react";
import { artifactAccessContract } from "@okouai/api-contracts/client/artifact-access";
import { apiClient$ } from "./api-client.ts";
import { navigateTo$, pathParams$ } from "./route.ts";
import { i18n } from "../i18n/index.ts";
import { updatePage$ } from "./react-router.ts";
import { hideAppSkeleton$ } from "./app-skeleton.ts";
import { accept } from "../lib/accept.ts";
import { ArtifactEditingUnavailable } from "../views/shared-artifact-page/artifact-content-editor.tsx";

export const setupArtifactContentEditor$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const artifactId = String(get(pathParams$)?.artifactId ?? "");
    const api = get(apiClient$)(artifactAccessContract);
    const params = { artifactId };
    const response = await accept(
      api.getEditableContent({
        params,
        fetchOptions: { signal, cache: "no-store" },
      }),
      [200, 400, 401, 403, 404],
      signal,
    );
    if (response.status !== 200) {
      set(updatePage$, createElement(ArtifactEditingUnavailable));
      await set(hideAppSkeleton$, signal);
      return;
    }
    await accept(
      api.visitEditorLink({
        params,
        body: undefined,
        fetchOptions: { signal },
      }),
      [200],
      signal,
    );
    const item = response.body;
    const prompt =
      item.kind === "site"
        ? i18n.t(
            ($) => {
              return $.artifacts.editor.sitePrompt;
            },
            {
              site: item.publicSlug,
              revision: item.revision,
            },
          )
        : i18n.t(
            ($) => {
              return $.artifacts.editor.filePrompt;
            },
            {
              artifactId,
              revision: item.revision,
              extension: item.filename.match(/\.[a-z0-9]{1,12}$/i)?.[0] ?? "",
            },
          );
    await set(
      navigateTo$,
      "/",
      { searchParams: new URLSearchParams({ prompt }), replace: true },
      signal,
    );
  },
);
