import { command } from "ccstate";
import { artifactCatalogContract } from "@okouai/api-contracts/client/artifact-catalog";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { navigateToNewChat$ } from "../okou-page/nav.ts";
import { ensureDraft$ } from "../okou-page/workspace-draft.ts";
import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { resetSignal } from "../utils.ts";

const resetAddToChat$ = resetSignal();

export const addCatalogArtifactToChat$ = command(
  async ({ get, set }, artifactId: string, pageSignal: AbortSignal) => {
    const signal = set(resetAddToChat$, pageSignal);
    const result = await accept(
      get(apiClient$)(artifactCatalogContract).get({
        params: { artifactId },
        query: { forChat: "1" },
        fetchOptions: { signal },
      }),
      [200, 403, 404],
    );
    signal.throwIfAborted();
    if (result.status !== 200 || !result.body.chatReference) {
      toast.error(
        i18n.t(($) => {
          return $.artifacts.sidebar.unavailable;
        }),
      );
      return;
    }

    const { draft } = await set(ensureDraft$, signal);
    await set(
      draft.prependComposerDraft$,
      {
        draftUserMessage: {
          version: 1,
          parts: [
            { type: "artifact", artifactId, titleSnapshot: result.body.title },
          ],
        },
        draftAttachments: null,
      },
      signal,
    );
    signal.throwIfAborted();
    const { projectId } = result.body.chatReference;
    if (projectId) {
      set(detachedNavigateTo$, ROUTES.project, { pathParams: { projectId } });
    } else {
      set(navigateToNewChat$, signal);
    }
  },
);
