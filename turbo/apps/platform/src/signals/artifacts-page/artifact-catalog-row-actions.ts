import { command, computed, state } from "ccstate";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { artifactCatalogContract } from "@okouai/api-contracts/client/artifact-catalog";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { accept } from "../../lib/accept.ts";
import { apiClient$ } from "../api-client.ts";
import { createArtifactDeletion } from "../artifact-deletion.ts";
import { navigateToNewChat$ } from "../okou-page/nav.ts";
import { ensureDraft$ } from "../okou-page/workspace-draft.ts";
import { ROUTES } from "../route-paths.ts";
import { detachedNavigateTo$ } from "../route.ts";
import { onRef, resetSignal } from "../utils.ts";

const resetAddToChat$ = resetSignal();

function createArtifactCatalogRowDeletionScope() {
  const activeRow$ = state<{
    readonly artifactId: string;
    readonly trigger: HTMLElement;
    readonly verifyOwnership: boolean;
  } | null>(null);
  const identity$ = computed((get) => {
    const row = get(activeRow$);
    return row?.verifyOwnership ? { artifactId: row.artifactId } : null;
  });
  const deletion = createArtifactDeletion(identity$, "catalog-row");
  const resetMenu$ = resetSignal();
  const dismiss$ = command(({ set }) => {
    set(resetMenu$);
  });

  return {
    ...deletion,
    // An open confirmation survives the originating row unmounting.
    menuTriggerRef$: onRef(
      command(
        ({ get, set }, element: HTMLButtonElement, signal: AbortSignal) => {
          signal.addEventListener(
            "abort",
            () => {
              if (
                get(activeRow$)?.trigger === element &&
                !get(deletion.pending$)
              ) {
                set(dismiss$);
              }
            },
            { once: true },
          );
        },
      ),
    ),
    menuOpenChanged$: command(
      (
        { get, set },
        artifactId: string,
        change: {
          readonly open: boolean;
          readonly trigger: Element | undefined;
          readonly selectingDelete: boolean;
          readonly verifyOwnership: boolean;
        },
        signal: AbortSignal,
      ) => {
        const { open, trigger, selectingDelete } = change;
        if (!open) {
          if (
            !selectingDelete &&
            get(activeRow$)?.artifactId === artifactId &&
            !get(deletion.pending$)
          ) {
            set(dismiss$);
          }
          return;
        }
        if (!(trigger instanceof HTMLElement)) {
          return;
        }
        signal.throwIfAborted();
        const menuSignal = set(resetMenu$, signal);
        set(activeRow$, {
          artifactId,
          trigger,
          verifyOwnership: change.verifyOwnership,
        });
        menuSignal.addEventListener(
          "abort",
          () => {
            set(activeRow$, null);
            set(deletion.clear$);
          },
          { once: true },
        );
      },
    ),
    requestFromMenu$: command(
      ({ get, set }, artifact: ArtifactSummary, signal: AbortSignal) => {
        signal.throwIfAborted();
        const row = get(activeRow$);
        if (row?.artifactId === artifact.id) {
          // The authorized row supplies the confirmation. DELETE rechecks access.
          set(deletion.request$, artifact, row.trigger);
        }
      },
    ),
    dismiss$,
  };
}

/** One open row menu/confirmation, independent of every preview surface. */
export const artifactCatalogRowDeletionScope =
  createArtifactCatalogRowDeletionScope();

export const addCatalogArtifactToChat$ = command(
  async ({ get, set }, artifactId: string, pageSignal: AbortSignal) => {
    set(artifactCatalogRowDeletionScope.dismiss$);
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
