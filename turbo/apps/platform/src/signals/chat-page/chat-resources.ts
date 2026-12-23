import { command, computed, state, type Computed } from "ccstate";
import type {
  ArtifactCatalogViewSignals,
  createThreadArtifactCatalogs,
} from "../artifacts-page/create-artifact-catalog-signals.ts";
import { artifactDetailPreview } from "../artifacts-page/artifact-catalog-preview.ts";
import { authenticatedWebFile } from "../../lib/message-url.ts";
import { toast } from "@okouai/ui/components/ui/sonner";
import { i18n } from "../../i18n/index.ts";
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import { writeToClipboard } from "../okou-page/clipboard.ts";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../hosted-site-url-changes.ts";
import type { ChatRelationSignals } from "./chat-relations.ts";
import type { ThreadPanelSignals } from "./thread-panel.ts";

export const copyChatResourceArtifact$ = command(
  async (
    { get, set },
    catalog: ReturnType<typeof createThreadArtifactCatalogs>["resources"],
    artifactId: string,
    signal: AbortSignal,
  ) => {
    set(catalog.copyId$, artifactId);
    const detailRequest = get(catalog.selectedArtifactDetail$);
    const detail = await detailRequest;
    signal.throwIfAborted();
    let url = detail ? artifactDetailPreview(detail).url : null;
    if (url && authenticatedWebFile(url)) {
      const preview = await set(
        catalog.ensureSelectedArtifactPreview$,
        artifactId,
        signal,
      );
      signal.throwIfAborted();
      url = preview ? await get(preview.shareUrl$) : null;
      signal.throwIfAborted();
    }
    if (get(catalog.selectedArtifactDetail$) !== detailRequest) {
      return;
    }
    if (url === null) {
      toast.error(
        i18n.t(($) => {
          return $.chat.sharing.copyFailed;
        }),
      );
      return;
    }
    const currentUrl = currentHostedSiteUrl(
      url.startsWith("/") ? new URL(url, window.location.origin).href : url,
      get(hostedSiteUrlChanges$),
    );
    const copied = await writeToClipboard(publicAttachmentUrl(currentUrl));
    signal.throwIfAborted();
    if (copied) {
      toast.success(
        i18n.t(($) => {
          return $.chat.sharing.linkCopied;
        }),
      );
    } else {
      toast.error(
        i18n.t(($) => {
          return $.chat.sharing.copyFailed;
        }),
      );
    }
  },
);

function createChatResourcePanelSignals(
  reloadCatalog$: ArtifactCatalogViewSignals["reload$"],
) {
  // A header popover like Emails: a press opens it, an outside press, focus
  // leaving or Escape closes it. Each thread visit builds a new panel graph,
  // so every visit starts closed.
  const open$ = state(false);
  return {
    open$: computed((get) => {
      return get(open$);
    }),
    setOpen$: command(
      ({ set }, open: boolean, galleryRefreshFailed: boolean) => {
        if (open && galleryRefreshFailed) {
          set(reloadCatalog$);
        }
        set(open$, open);
      },
    ),
  };
}

export function createChatResourceSignals(
  catalog: ReturnType<typeof createThreadArtifactCatalogs>["resources"],
  initialEventsReady$: Computed<boolean>,
  relations: Pick<ChatRelationSignals, "origin$" | "chats" | "closeMessages$">,
  gallery: Pick<ThreadPanelSignals, "artifactCatalog" | "target$">,
) {
  const panel = createChatResourcePanelSignals(catalog.reload$);
  // Opening resources can retry a failed read from the already-open gallery.
  const openGalleryCatalog$ = computed((get) => {
    return get(gallery.target$)?.type === "artifacts"
      ? get(gallery.artifactCatalog.catalog$)
      : null;
  });
  const content$ = computed(async (get) => {
    if (!get(initialEventsReady$)) {
      return null;
    }
    return await get(catalog.catalog$);
  });
  // Draw only once every source has answered so the panel never grows in
  // steps. The panel reads this only while it shows, so a chat whose panel
  // never opens loads nothing; a reopened panel reuses the cached answer.
  const ready$ = computed(async (get) => {
    // Initial events change the relation revision, invalidating earlier reads.
    if (!get(initialEventsReady$)) {
      return false;
    }
    // A failed source still draws: the panel explains the failure.
    await Promise.allSettled([get(content$), get(relations.chats.data$)]);
    return true;
  });
  const expandedSections$ = state({
    chats: false,
    artifacts: false,
  });
  return {
    expandedSections$: computed((get) => {
      return get(expandedSections$);
    }),
    toggleSection$: command(
      ({ get, set }, section: "chats" | "artifacts", trigger: HTMLElement) => {
        if (get(expandedSections$)[section]) {
          // A collapsed preview may hide the chat whose messages are open.
          if (section === "chats") {
            set(relations.closeMessages$);
          }
          const group = trigger.closest("section");
          const scroll = trigger.closest<HTMLElement>("[data-resource-scroll]");
          if (group && scroll) {
            const top =
              group.getBoundingClientRect().top -
              scroll.getBoundingClientRect().top;
            if (top < 0 || top > scroll.clientHeight - 28) {
              scroll.scrollTop += top;
            }
          }
        }
        set(expandedSections$, (expanded) => {
          return { ...expanded, [section]: !expanded[section] };
        });
      },
    ),
    content$,
    ready$,
    catalog,
    openGalleryCatalog$,
    ...panel,
  };
}

export type ChatResourceSignals = ReturnType<typeof createChatResourceSignals>;
