import { browserOwnerProfiles } from "@okouai/db/schema/browser-owner";
import { browserChatSessions } from "@okouai/db/schema/browser-chat-session";
import { array, string } from "zod";
import { command } from "ccstate";
import { and, eq, exists } from "drizzle-orm";
import { QueryBuilder } from "drizzle-orm/pg-core";
import type { BrowserDisplaySize } from "@okouai/core/browser-display";
import { db$ } from "../external/db";
import { settleIncludingAbort } from "../utils";
import { decryptPersistentSecretValue } from "./crypto.utils";
import {
  controlBrowserOwner$,
  type BrowserPublicAuthority,
  type BrowserOwnerResult,
} from "./browser-owner.service";
import {
  BrowserUseProviderError,
  prepareManagedBrowserUseWindow,
  tryCloseBrowserUseWindow,
  type BrowserUseWindowCandidate,
  type BrowserUseNativeConnection,
} from "./browser-use.service";

const CLEANUP_TIMEOUT_MS = 15_000;
const unavailable = { outcome: "unavailable" } as const;
interface WindowCandidateCleanup extends BrowserUseNativeConnection {
  readonly instanceId: string;
  candidate?: BrowserUseWindowCandidate;
  publicationUncertain: boolean;
}

const cleanupWindowCandidate$ = command(
  async (
    { get },
    args: WindowCandidateCleanup,
    signal: AbortSignal,
  ): Promise<void> => {
    if (!args.candidate || args.publicationUncertain) {
      // A read cannot exclude a late write, even when another winner is
      // visible. Only a settled publication permits exact loser cleanup.
      return;
    }
    const references = await get(db$)
      .select({
        primaryWindowId: browserChatSessions.primaryWindowId,
      })
      .from(browserChatSessions)
      .where(
        and(
          eq(browserChatSessions.instanceId, args.instanceId),
          eq(
            browserChatSessions.primaryWindowId,
            args.candidate.primaryWindowId,
          ),
        ),
      );
    signal.throwIfAborted();
    if (references.length > 0) {
      return;
    }
    await tryCloseBrowserUseWindow(
      args,
      args.candidate.primaryWindowId,
      signal,
    );
  },
);

interface BrowserOwnerWindowInput extends BrowserUseNativeConnection {
  readonly initialDisplay?: BrowserDisplaySize;
  readonly owner: BrowserPublicAuthority;
  readonly instanceId: string;
  readonly initial: boolean;
}

async function decodeSavedTabUrls(
  encryptedTabUrls: string | null,
  userId: string,
  signal: AbortSignal,
): Promise<readonly string[]> {
  if (encryptedTabUrls === null) {
    return [];
  }
  const decoded = await decryptPersistentSecretValue(encryptedTabUrls, {
    userId,
  });
  signal.throwIfAborted();
  return array(string().max(8192)).parse(JSON.parse(decoded));
}

/** Publish only a fully prepared native window. */
export const createBrowserOwnerWindow$ = command(
  async (
    { get, set },
    input: BrowserOwnerWindowInput,
    signal: AbortSignal,
  ): Promise<BrowserOwnerResult> => {
    const [snapshot] = await get(db$)
      .select({ encryptedTabUrls: browserChatSessions.encryptedTabUrls })
      .from(browserOwnerProfiles)
      .leftJoin(
        browserChatSessions,
        and(
          eq(browserChatSessions.chatThreadId, input.owner.chatThreadId),
          eq(browserChatSessions.orgId, input.owner.orgId),
          eq(browserChatSessions.userId, input.owner.userId),
        ),
      )
      .where(
        and(
          eq(browserOwnerProfiles.orgId, input.owner.orgId),
          eq(browserOwnerProfiles.userId, input.owner.userId),
          eq(browserOwnerProfiles.instanceId, input.instanceId),
          eq(browserOwnerProfiles.status, "active"),
          // The creating request owns first-window setup. Other admissions
          // need a registered window, not just a published provider session.
          input.initial
            ? undefined
            : exists(
                new QueryBuilder()
                  .select({ chatThreadId: browserChatSessions.chatThreadId })
                  .from(browserChatSessions)
                  .where(eq(browserChatSessions.instanceId, input.instanceId)),
              ),
        ),
      );
    signal.throwIfAborted();
    if (!snapshot) {
      return unavailable;
    }
    const tabUrls = await decodeSavedTabUrls(
      snapshot.encryptedTabUrls,
      input.owner.userId,
      signal,
    );
    const cleanup: WindowCandidateCleanup = {
      instanceId: input.instanceId,
      cdpUrl: input.cdpUrl,
      extension: input.extension,
      publicationUncertain: false,
    };
    const runCleanup = () => {
      // This cleanup owns its deadline; even expiry cannot replace admission's
      // result. An unreferenced residual window is reclaimed at Browser stop.
      return settleIncludingAbort(
        set(
          cleanupWindowCandidate$,
          cleanup,
          AbortSignal.timeout(CLEANUP_TIMEOUT_MS),
        ),
      );
    };
    const prepared = await prepareManagedBrowserUseWindow(
      {
        cdpUrl: input.cdpUrl,
        extension: input.extension,
        initial: input.initial,
        initialDisplay: input.initialDisplay,
        tabUrls,
      },
      signal,
    );
    cleanup.candidate = prepared.candidate;
    if (signal.aborted) {
      await runCleanup();
      signal.throwIfAborted();
    }
    if (prepared.kind === "error") {
      // Skip synchronous CDP cleanup when preparation itself failed at the
      // provider boundary; a stalled/dropped socket would otherwise stack
      // another 15 s deadline on top of the failure. Unadmitted windows are
      // reclaimed when the physical Browser stops.
      if (!(prepared.error instanceof BrowserUseProviderError)) {
        await runCleanup();
        signal.throwIfAborted();
      }
      throw prepared.error;
    }
    const publication = await settleIncludingAbort(async () => {
      cleanup.publicationUncertain = true;
      const published = await set(
        controlBrowserOwner$,
        input.owner,
        {
          kind: "admit",
          instanceId: input.instanceId,
          primaryWindowId: prepared.candidate.primaryWindowId,
        },
        signal,
      );
      cleanup.publicationUncertain = false;
      return published;
    });
    if (signal.aborted) {
      await runCleanup();
      signal.throwIfAborted();
    }
    const accepted =
      publication.ok &&
      publication.value.outcome === "accepted" &&
      publication.value.window?.primaryWindowId ===
        prepared.candidate.primaryWindowId;
    if (!accepted) {
      await runCleanup();
      signal.throwIfAborted();
    }
    if (!publication.ok) {
      if (cleanup.publicationUncertain) {
        throw new BrowserUseProviderError(
          502,
          "BROWSER_USE_WINDOW_PUBLICATION_UNCERTAIN",
          "Managed Browser window publication could not be confirmed",
        );
      }
      throw publication.error;
    }
    return accepted ? publication.value : unavailable;
  },
);
