import { command, computed, state, type Computed, type Command } from "ccstate";
import { artifactReferencesContract } from "@okouai/api-contracts/client/artifact-references";
import type { MessageArtifactDetail } from "@okouai/api-contracts/contracts/message-artifact";
import type { ChatThreadArtifactFile } from "@okouai/api-contracts/contracts/chat-threads";
import { accept } from "../../lib/accept.ts";
import { messageArtifactKey } from "../../views/okou-page/attachment-url.ts";
import { resetSignal } from "../utils.ts";
import { apiClient$ } from "../api-client.ts";
import { createCardSignalsRegistry } from "./card-signal-map.ts";
import { isPreviewableChatUrl } from "./parse-body-blocks.ts";

type MessageArtifactRead = Computed<Promise<MessageArtifactDetail | null>>;
export interface MessageArtifactReads {
  readonly beginOpen$: Command<AbortSignal, AbortSignal[]>;
  readonly invalidateDetail$: Command<boolean, [string]>;
  readonly detail$: MessageArtifactRead;
  readonly item$: Computed<Promise<ChatArtifactPreviewItem | undefined>>;
}
export const emptyPreviewItem$ = computed(() => {
  return Promise.resolve(undefined);
});
/** One URL read for metadata, ownership, quotes and the optional Drive toolbar. */
export function createMessageArtifactReads(
  threadId: string,
  source: string | Computed<string | undefined>,
  beginOpen$ = resetSignal(),
) {
  const revision$ = state(0);
  // Ably only carries an ID. Unopened links must stay lazy when another
  // artifact changes. Only route notifications to a known publication.
  const publication$ = computed((get): { artifactId?: string } => {
    get(revision$);
    return {};
  });
  const detail$: MessageArtifactRead = computed(async (get) => {
    const url = typeof source === "string" ? source : get(source);
    if (!url || !isPreviewableChatUrl(url)) {
      return null;
    }
    const publication = get(publication$);
    const result = await accept(
      get(apiClient$)(artifactReferencesContract).byUrl({ query: { url } }),
      [200, 404],
      undefined,
      { showErrorToast: false },
    );
    const detail = result.status === 200 ? result.body : null;
    publication.artifactId = detail?.owner?.artifactId;
    return detail;
  });
  // Only the open preview's action bar subscribes to the viewing chat's selected Drive account.
  const item$ = computed(async (get) => {
    const detail = await get(detail$);
    const item = ownedPreviewItem(detail);
    if (!item?.file.artifactId || !detail?.owner) {
      return item;
    }
    const result = await accept(
      get(apiClient$)(artifactReferencesContract).driveStatus({
        params: { publicationId: detail.owner.publicationId },
        query: { chatThreadId: threadId },
      }),
      [200, 404],
      undefined,
      { showErrorToast: false },
    );
    const drive = result.status === 200 ? result.body : null;
    return drive ? { file: { ...item.file, ...drive } } : item;
  });
  return {
    detail$,
    item$,
    beginOpen$,
    revision$: computed((get) => {
      return get(revision$);
    }),
    invalidateDetail$: command(({ get, set }, artifactId: string) => {
      if (artifactId !== get(publication$).artifactId) {
        return false;
      }
      set(revision$, (value) => {
        return value + 1;
      });
      return true;
    }),
  };
}

/** Repeated links in a transcript or gallery share their reads. */
export function createMessageArtifactDetails(threadId: string) {
  const beginOpen$ = resetSignal();
  return createCardSignalsRegistry(messageArtifactKey, (url: string) => {
    return createMessageArtifactReads(threadId, url, beginOpen$);
  });
}

export interface ChatArtifactPreviewItem {
  readonly file: ChatThreadArtifactFile;
}

/** Only an owned publication supplies management, Drive, and quote identities. */
export function ownedPreviewItem(
  detail: MessageArtifactDetail | null,
): ChatArtifactPreviewItem | undefined {
  if (!detail?.owner) {
    return undefined;
  }
  const { owner, preview } = detail;
  const hosted =
    preview.kind === "website" || preview.kind === "presentation-html"
      ? preview
      : undefined;
  return {
    file: {
      id: owner.fileId,
      artifactId: owner.artifactId,
      createdAt: owner.createdAt,
      title: owner.title,
      filename: detail.filename,
      url: detail.url,
      size: detail.size ?? 0,
      contentType: detail.contentType,
      aliasUrl: hosted?.aliasUrl,
      artifactKind: hosted?.kind === "website" ? "hosted-site" : hosted?.kind,
    },
  };
}
