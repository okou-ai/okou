import { command, computed, state, type Computed } from "ccstate";
import {
  readCatalogDetail,
  type createThreadResourceCatalog,
} from "../artifacts-page/create-artifact-catalog-signals.ts";
import { artifactDetailPreview } from "../artifacts-page/artifact-catalog-preview.ts";
import { apiClient$ } from "../api-client.ts";
import { readWebFileToken } from "../attachment-resource-url.ts";
import { authenticatedWebFile } from "../../lib/message-url.ts";
import type { ArtifactSummary } from "@okouai/api-contracts/contracts/artifact-catalog";
import { publicAttachmentUrl } from "../../views/okou-page/attachment-url.ts";
import {
  currentHostedSiteUrl,
  hostedSiteUrlChanges$,
} from "../hosted-site-url-changes.ts";
import type { ChatRelationSignals } from "./chat-relations.ts";

// Each visible row resolves independently. Clipboard writes must stay in the click.
function resourceCopyUrl(artifact: ArtifactSummary, threadId: string) {
  return computed(async (get) => {
    if (artifact.kind === "hosted-site" && artifact.aliasUrl) {
      return get(hostedSiteUrlChanges$)[artifact.aliasUrl] ?? artifact.aliasUrl;
    }
    let url = artifact.kind === "file" ? artifact.sourceUrl : undefined;
    if (!url) {
      const detail = await readCatalogDetail(
        get(apiClient$),
        artifact.id,
        threadId,
      );
      if (!detail) {
        return null;
      }
      url = artifactDetailPreview(detail).url;
    }
    const file = authenticatedWebFile(url);
    if (file) {
      if (artifact.visibility === "private") {
        return null;
      }
      const token = await readWebFileToken(get(apiClient$), file.id, false);
      return token.publicUrl;
    }
    const absolute = url.startsWith("/")
      ? new URL(url, window.location.origin).href
      : url;
    return artifact.kind === "file"
      ? publicAttachmentUrl(absolute)
      : currentHostedSiteUrl(absolute, get(hostedSiteUrlChanges$));
  });
}

export function createChatResourceSignals(
  catalog: ReturnType<typeof createThreadResourceCatalog>,
  initialEventsReady$: Computed<boolean>,
  relations: Pick<ChatRelationSignals, "origin$" | "chats" | "closeMessages$">,
) {
  const open$ = state(false);
  const content$ = computed(async (get) => {
    if (!get(initialEventsReady$)) {
      return null;
    }
    const { artifacts, nextCursor } = await get(catalog.catalog$);
    return {
      artifacts: artifacts.map((artifact) => {
        return {
          ...artifact,
          copyUrl$: resourceCopyUrl(artifact, catalog.chatThreadId),
        };
      }),
      nextCursor,
    };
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
    open$: computed((get) => {
      return get(open$);
    }),
    setOpen$: command(({ set }, open: boolean) => {
      set(open$, open);
    }),
  };
}

export type ChatResourceSignals = ReturnType<typeof createChatResourceSignals>;

export type ChatResourceArtifact = ArtifactSummary & {
  readonly copyUrl$: ReturnType<typeof resourceCopyUrl>;
};
