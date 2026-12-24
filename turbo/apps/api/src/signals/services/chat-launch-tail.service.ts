import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import { and, eq, sql } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import { canonicalChatEventUserMessage } from "./canonical-chat-event-read.service";
import { generateAndPersistChatThreadTitle$ } from "./chat-title.service";
import { estimateLaunchedRun$ } from "./run-estimate.service";

/** Removing the input before any external I/O makes even concurrent deliveries
 * at most once. A terminal or detached Run no longer has work to claim. */
export const consumeChatLaunch$ = command(
  async ({ set }, runId: string, signal: AbortSignal) => {
    const db = set(writeDb$);
    const launch = db
      .select({
        runId: activeAgentRuns.runId,
        snapshot: activeAgentRuns.launchSnapshot,
        threadId: chatThreads.id,
        userId: chatThreads.userId,
        orgId: chatThreads.orgId,
        title: chatThreads.title,
        renamedAt: chatThreads.renamedAt,
        userMessage: canonicalChatEventUserMessage().as("user_message"),
      })
      .from(activeAgentRuns)
      .innerJoin(
        chatThreads,
        and(
          eq(chatThreads.id, activeAgentRuns.chatThreadId),
          eq(chatThreads.orgId, activeAgentRuns.orgId),
          eq(chatThreads.userId, activeAgentRuns.userId),
        ),
      )
      .innerJoin(
        chatEvents,
        and(
          eq(chatEvents.id, activeAgentRuns.runId),
          eq(chatEvents.chatThreadId, chatThreads.id),
          eq(chatEvents.eventType, "input.prompt"),
        ),
      )
      .where(
        and(
          eq(activeAgentRuns.runId, runId),
          eq(activeAgentRuns.triggerSource, "web"),
        ),
      )
      .as("launch");
    const [claimed] = await db
      .update(activeAgentRuns)
      .set({
        launchSnapshot: sql`${activeAgentRuns.launchSnapshot} - 'chatLaunch'`,
      })
      .from(launch)
      .where(
        and(
          eq(activeAgentRuns.runId, launch.runId),
          eq(activeAgentRuns.chatThreadId, launch.threadId),
          sql`${activeAgentRuns.launchSnapshot} ? 'chatLaunch'`,
        ),
      )
      .returning({
        snapshot: launch.snapshot,
        threadId: launch.threadId,
        userId: launch.userId,
        orgId: launch.orgId,
        title: launch.title,
        renamedAt: launch.renamedAt,
        userMessage: launch.userMessage,
      });
    signal.throwIfAborted();
    if (
      !claimed ||
      claimed.snapshot?.schemaVersion !== 5 ||
      !claimed.snapshot.chatLaunch
    ) {
      return;
    }
    const { title, estimate } = claimed.snapshot.chatLaunch;
    const { threadId, userId, orgId, userMessage } = claimed;
    const owner = { threadId, userId, orgId };
    const work: Promise<void>[] = [];
    const needsTitle =
      title && claimed.title === null && claimed.renamedAt === null;
    if (needsTitle && userMessage) {
      work.push(
        set(
          generateAndPersistChatThreadTitle$,
          { ...owner, userMessage, titled: false },
          signal,
        ),
      );
    }
    if (estimate) {
      work.push(
        set(estimateLaunchedRun$, { ...owner, runId, ...estimate }, signal),
      );
    }
    await Promise.all(work);
    signal.throwIfAborted();
  },
);
