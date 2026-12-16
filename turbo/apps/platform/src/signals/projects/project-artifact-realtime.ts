import { command } from "ccstate";
import { object, string, unknown } from "zod";
import { canonicalProjectChatThreads$ } from "../chat-page/chat-thread-event-sourcing.ts";
import { setAblyPayloadLoop$ } from "../realtime.ts";
import { invalidateProjectArtifactCandidates$ } from "./project-artifact-candidates.ts";

const noticeSchema = object({ name: string().nullable(), data: unknown() });
const CATALOG_NOTICE_PREFIX = "chatArtifactCatalogChanged:";

const receiveArtifactNotice$ = command(
  ({ get, set }, notice: unknown, signal: AbortSignal): boolean => {
    signal.throwIfAborted();
    const parsed = noticeSchema.safeParse(notice);
    if (parsed.success && parsed.data.name?.startsWith(CATALOG_NOTICE_PREFIX)) {
      const threadId = parsed.data.name.slice(CATALOG_NOTICE_PREFIX.length);
      const projectId = get(canonicalProjectChatThreads$).find((thread) => {
        return thread.id === threadId;
      })?.projectId;
      if (projectId) {
        set(invalidateProjectArtifactCandidates$, projectId);
      }
    }
    return false;
  },
);

/** One listener on the existing user channel covers every retained Project. */
export const subscribeProjectArtifactCandidates$ = command(
  ({ set }, signal: AbortSignal): void => {
    set(
      setAblyPayloadLoop$,
      {
        scope: "user",
        topic: null,
        includeMessage: true,
        loopCommand$: receiveArtifactNotice$,
      },
      signal,
    );
  },
);
