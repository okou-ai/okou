import { command } from "ccstate";
import { and, eq } from "drizzle-orm";
import { agentRuns } from "@okouai/db/runtime/agent-run";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import {
  isFeatureEnabled,
  isFeatureSwitchAvailable,
} from "@okouai/core/feature-switch";
import {
  parsePresentationDelivery,
  type PresentationDelivery,
  type PresentationOutput,
} from "@okouai/api-contracts/contracts/presentation-delivery";
import { writeDb$ } from "../external/db";
import { insertRecommendedFollowupsEvent$ } from "./chat-event-shared.service";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { canonicalChatEventContent } from "./canonical-chat-event-read.service";
import { chatEventTypeIn } from "./chat-event-type.service";

const PPTX_CONTENT_TYPE =
  "application/vnd.openxmlformats-officedocument.presentationml.presentation";

export const recordPresentationDelivery$ = command(
  async (
    { set },
    input: {
      readonly output: PresentationOutput;
      readonly runId: string;
      readonly userId: string;
      readonly orgId: string;
      readonly fileId: string;
      readonly filename: string;
      readonly contentType: string;
      readonly size: number;
      readonly url: string;
    },
    signal: AbortSignal,
  ): Promise<boolean> => {
    const feature = FeatureSwitchKey.PresentationDeliveryActions;
    if (!isFeatureSwitchAvailable(feature, input)) {
      return true;
    }
    const context = await set(
      loadUserFeatureSwitchContext$,
      input.orgId,
      input.userId,
      signal,
    );
    if (!isFeatureEnabled(feature, context)) {
      return true;
    }

    const { output } = input;
    const isVideo = output.kind === "action" && output.action === "video";
    const expectedExtension = isVideo ? ".mp4" : ".pptx";
    const expectedContentType = isVideo ? "video/mp4" : PPTX_CONTENT_TYPE;
    if (
      input.size <= 0 ||
      input.contentType !== expectedContentType ||
      !input.filename.toLowerCase().endsWith(expectedExtension)
    ) {
      return false;
    }

    const database = set(writeDb$);
    const [run] = await database
      .select({ threadId: agentRuns.chatThreadId })
      .from(agentRuns)
      .where(
        and(
          eq(agentRuns.id, input.runId),
          eq(agentRuns.orgId, input.orgId),
          eq(agentRuns.userId, input.userId),
        ),
      )
      .limit(1);
    signal.throwIfAborted();
    if (!run?.threadId) {
      return true;
    }

    let presentation: PresentationDelivery = {
      fileId: input.fileId,
      filename: input.filename,
      url: input.url,
      completedActions: [],
    };
    if (output.kind === "action") {
      const [event] = await database
        .select({
          content: canonicalChatEventContent(),
          runId: chatEvents.runId,
        })
        .from(chatEvents)
        .innerJoin(agentRuns, eq(chatEvents.runId, agentRuns.id))
        .where(
          and(
            eq(chatEvents.id, output.sourceEventId),
            eq(chatEvents.chatThreadId, run.threadId),
            eq(agentRuns.orgId, input.orgId),
            eq(agentRuns.userId, input.userId),
            eq(agentRuns.status, "completed"),
            chatEventTypeIn(["output.followups"]),
          ),
        )
        .limit(1);
      signal.throwIfAborted();
      const source = event ? parsePresentationDelivery(event.content) : null;
      if (
        !source ||
        event?.runId === input.runId ||
        source.fileId === input.fileId
      ) {
        return false;
      }
      const completedActions = source.completedActions.filter((action) => {
        return action !== output.action && (isVideo || action !== "video");
      });
      presentation = {
        ...(isVideo ? source : presentation),
        completedActions: [...completedActions, output.action],
        sourceEventId: output.sourceEventId,
      };
    }

    await set(
      insertRecommendedFollowupsEvent$,
      {
        runId: input.runId,
        threadId: run.threadId,
        orgId: input.orgId,
        userId: input.userId,
        outputFileId: input.fileId,
        presentation,
        markRead: false,
      },
      signal,
    );
    return true;
  },
);
