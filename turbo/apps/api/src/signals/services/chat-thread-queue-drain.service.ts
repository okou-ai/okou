import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";

import { logger } from "../../lib/log";
import { db$ } from "../external/db";
import { settle } from "../utils";
import type { AgentRunContextSignals } from "./agent-run-context.signals";
import type { EnqueuedChatInputFacts } from "./chat-run-preparation-facts";
import {
  chatInputEnqueueCommits$,
  type ChatInputEnqueueCommit,
} from "./chat-input-enqueue-observation";
import type { ChatQueueWaitReason } from "./chat-queue-wait-reason";
import {
  pickChatThread$,
  pickOrgQueuedChatThreads$,
} from "./pick-chat-run.service";
import {
  listQueuedChatThreadOrgIds$,
  type PublishedChatThreadLease,
} from "./queued-chat-thread.service";

const L = logger("ChatThreadQueue");

/**
 * The integration wait reason for one enqueued input, read after that
 * enqueue's pick has finished and never from the pick's return value, since
 * another picker may hold the thread lease (design §5.2):
 * - a later chat_events row revoking the input means it was already handled
 *   (a run claimed it, it was rejected, or the user recalled it);
 * - otherwise a thread in `active_agent_runs` is running, and the input steers
 *   into that run;
 * - otherwise the input waits for an organization slot.
 * Rare cases, such as an earlier queued input rejected ahead of this one, may
 * report `org-full` for an idle thread; that gap is accepted.
 */
export const enqueuedChatQueueWaitReason$ = command(
  async (
    { get },
    input: {
      readonly chatThreadId: string;
      readonly eventId: string;
    },
    signal: AbortSignal,
  ): Promise<ChatQueueWaitReason> => {
    const database = get(db$);
    const [revoker] = await database
      .select({ id: chatEvents.id })
      .from(chatEvents)
      .where(
        and(
          eq(chatEvents.chatThreadId, input.chatThreadId),
          eq(chatEvents.revokesEventId, input.eventId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (revoker) {
      return "handled";
    }
    const [active] = await database
      .select({ runId: activeAgentRuns.runId })
      .from(activeAgentRuns)
      .where(eq(activeAgentRuns.chatThreadId, input.chatThreadId))
      .limit(1);
    signal.throwIfAborted();
    return active ? "running" : "org-full";
  },
);

/** Pick once. The entry owns all post-pick work. */
export const pickEnqueuedChatThread$ = command(
  async (
    { set },
    input: {
      readonly orgId: string;
      readonly chatThreadId: string;
      readonly enqueueCommit?: ChatInputEnqueueCommit;
      readonly publishedLease?: PublishedChatThreadLease;
      readonly context?: AgentRunContextSignals;
      readonly requestInput?: EnqueuedChatInputFacts;
    },
    signal: AbortSignal,
  ) => {
    const receipt = input.enqueueCommit;
    if (receipt) {
      set(chatInputEnqueueCommits$, (previous) => {
        return new Map(previous).set(receipt.eventId, receipt);
      });
    }
    const { result } = await set(pickChatThread$, input, signal);
    return result;
  },
);

/** Keyset page size for passes over queued threads and organizations. */
const PICK_PAGE_SIZE = 100;

/**
 * Cron pass: org-pick every organization that has a queued row, without a
 * bound, until the table is exhausted or the request ends.
 */
export const pickAllQueuedOrgs$ = command(
  async ({ set }, signal: AbortSignal): Promise<void> => {
    let after: string | undefined;
    while (true) {
      const orgIds = await set(
        listQueuedChatThreadOrgIds$,
        {
          limit: PICK_PAGE_SIZE,
          ...(after === undefined ? {} : { after }),
        },
        signal,
      );
      signal.throwIfAborted();
      for (const orgId of orgIds) {
        const picked = await settle(
          set(pickOrgQueuedChatThreads$, { orgId }, signal),
          signal,
        );
        if (!picked.ok) {
          L.error("Failed to pick queued organization", {
            orgId,
            error: picked.error,
          });
        }
      }
      const last = orgIds.at(-1);
      if (orgIds.length < PICK_PAGE_SIZE || last === undefined) {
        return;
      }
      after = last;
    }
  },
);
