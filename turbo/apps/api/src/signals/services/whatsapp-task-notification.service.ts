import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import { chatThreads } from "@okouai/db/runtime/chat-thread";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { env } from "../../lib/env";
import {
  captureAgentPhoneSend$,
  isAgentPhoneWhatsappWindowClosed,
  sendAgentPhoneMessage$,
  type AgentPhoneSentMessage,
} from "../external/agentphone-client";
import { db$ } from "../external/db";

export interface WhatsappCompletedTask {
  readonly name: string;
  readonly resultUrl: string;
}

export const loadWhatsappCompletedTask$ = command(
  async (
    { get },
    args: {
      readonly runId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly chatThreadId?: string;
    },
    signal: AbortSignal,
  ): Promise<WhatsappCompletedTask | undefined> => {
    const db = get(db$);
    const [thread] = args.chatThreadId
      ? await db
          .select({ id: chatThreads.id, title: chatThreads.title })
          .from(chatThreads)
          .where(
            and(
              eq(chatThreads.id, args.chatThreadId),
              eq(chatThreads.userId, args.userId),
              eq(chatThreads.orgId, args.orgId),
            ),
          )
          .limit(1)
      : await db
          .select({ id: chatThreads.id, title: chatThreads.title })
          .from(activeAgentRuns)
          .innerJoin(
            chatThreads,
            eq(chatThreads.id, activeAgentRuns.chatThreadId),
          )
          .where(
            and(
              eq(activeAgentRuns.runId, args.runId),
              eq(activeAgentRuns.userId, args.userId),
              eq(activeAgentRuns.orgId, args.orgId),
              eq(chatThreads.userId, args.userId),
            ),
          )
          .limit(1);
    signal.throwIfAborted();
    if (!thread) {
      return undefined;
    }
    return {
      name: (thread.title?.trim() || "Okou task").replace(/\s+/gu, " "),
      resultUrl: `${env("APP_URL")}/chats/${thread.id}`,
    };
  },
);

export const sendWhatsappTextWithTaskFallback$ = command(
  async (
    { set },
    args: {
      readonly agentphoneAgentId: string;
      readonly toNumber: string;
      readonly replyToMessageId?: string;
      readonly body: string;
      readonly completedTask?: WhatsappCompletedTask;
    },
    signal: AbortSignal,
  ): Promise<{
    readonly message: AgentPhoneSentMessage;
    readonly body: string;
    readonly template: "okou_task_completed" | undefined;
  }> => {
    const sent = await set(
      captureAgentPhoneSend$,
      { ...args, channel: "whatsapp" },
      signal,
    );
    if (sent.ok) {
      // Return accepted receipts for caller-owned durable recording.
      return { message: sent.value, body: args.body, template: undefined };
    }
    signal.throwIfAborted();
    if (!args.completedTask || !isAgentPhoneWhatsappWindowClosed(sent.error)) {
      throw sent.error;
    }
    const { name, resultUrl } = args.completedTask;
    const template = "okou_task_completed" as const;
    const body = `Your requested Okou task "${name}" is complete. Open ${resultUrl} to view the result.`;
    // A template cannot quote the rejected message. This is a single notification,
    // not a retry of the answer or an attempt to reopen the free-form window.
    const message = await set(
      sendAgentPhoneMessage$,
      {
        agentphoneAgentId: args.agentphoneAgentId,
        toNumber: args.toNumber,
        channel: "whatsapp",
        body,
        template: {
          name: template,
          language: "en_US",
          variables: [name, resultUrl],
        },
      },
      signal,
    );
    return { message, body, template };
  },
);
