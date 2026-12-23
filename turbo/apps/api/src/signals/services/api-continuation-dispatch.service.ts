import { discordChatIngress } from "@okouai/db/schema/discord-chat-ingress";
import { feishuChatIngress } from "@okouai/db/schema/feishu-chat-ingress";
import { slackChatIngress } from "@okouai/db/schema/slack-chat-ingress";
import { eq } from "drizzle-orm";
import { writeDb$ } from "../external/db";
import {
  publishCancelToRunnerGroup$,
  publishRunActivation$,
} from "../external/realtime";
import { scheduleAgentPhoneChannelChat$ } from "./agentphone.service";
import { scheduleTeamsChannelChat$ } from "./teams-dispatch.service";
import { scheduleTelegramChannelChat$ } from "./telegram-post.service";
import { unfurlSlackArtifactLinks$ } from "./slack-link-unfurl.service";
import { promptSlackArtifactChannelSharing$ } from "./slack-artifact-channel-sharing.service";
import { dispatchTerminalTask$ } from "./api-terminal-task.service";
import { command } from "ccstate";
import type { ApiContinuation } from "../../lib/api-continuation";
import { logger } from "../../lib/log";
import { joinAllInOrder, settle, tapError } from "../utils";
import {
  publishEnqueuedNormalSend$,
  publishNormalSendChanges$,
} from "./chat-events.command";
import { publishTemplateUsage$ } from "./template-usage-telemetry";
import { warmMemoryArchive$ } from "./execution-storage.service";
import { publishEnqueuedWorkflowInput$ } from "./workflow-automation-run.service";
import { pickOrgQueuedChatThreads$ } from "./pick-chat-run.service";
import {
  pickEnqueuedChatThread$,
  notifyRunningChatRunOfPendingInput$,
} from "./chat-thread-queue-drain.service";
import { processCanonicalFeishuIngress$ } from "./canonical-feishu-ingress-processor.service";
import { processCanonicalSlackIngress$ } from "./canonical-slack-ingress-processor.service";
import { processCanonicalDiscordIngress$ } from "./canonical-discord-ingress-processor.service";
import { continueIntegrationRecovery$ } from "./integration-recovery-continuation.service";
import { generateAndPersistChatThreadTitle$ } from "./chat-title.service";
import { estimateLaunchedRun$ } from "./run-estimate.service";
import { runTerminalChatCallbackSideEffects$ } from "./internal-chat-run-callback.service";
import {
  executeOnboardingRecommendationWork$,
  ONBOARDING_RECOMMENDATION_WORK_TIMEOUT_MS,
} from "./onboarding-recommendation.service";

const L = logger("ApiContinuationDispatch");

type IngressWake = Extract<ApiContinuation, { ingressId: string }>;
const processIngress$ = command(
  async ({ set }, job: IngressWake, signal: AbortSignal) => {
    switch (job.kind) {
      case "slack-ingress": {
        return await set(processCanonicalSlackIngress$, job, signal);
      }
      case "feishu-ingress": {
        return await set(processCanonicalFeishuIngress$, job, signal);
      }
      case "discord-ingress": {
        return await set(processCanonicalDiscordIngress$, job, signal);
      }
    }
  },
);

// The canonical ingress owns provider retries and user-facing errors. Once it
// records the disposition, the wake is complete. A database or transport
// failure with no such receipt must still reach the API task retry policy.
const deliverIngressWake$ = command(
  async ({ set }, job: IngressWake, signal: AbortSignal) => {
    const result = await settle(set(processIngress$, job, signal), signal);
    signal.throwIfAborted();
    if (result.ok) {
      return;
    }
    const table =
      job.kind === "discord-ingress"
        ? discordChatIngress
        : job.kind === "slack-ingress"
          ? slackChatIngress
          : feishuChatIngress;
    const [receipt] = await set(writeDb$)
      .select({ status: table.status })
      .from(table)
      .where(eq(table.id, job.ingressId))
      .limit(1);
    signal.throwIfAborted();
    if (
      !receipt ||
      !["terminal", "retryable", "failed"].includes(receipt.status)
    ) {
      throw result.error;
    }
  },
);

const dispatchChannelTask$ = command(
  async (
    { set },
    job: Extract<
      ApiContinuation,
      {
        kind:
          | "slack-unfurl"
          | "slack-sharing-prompt"
          | "agentphone-queue"
          | "teams-queue"
          | "telegram-queue"
          | "slack-ingress"
          | "feishu-ingress"
          | "discord-ingress";
      }
    >,
    signal: AbortSignal,
  ): Promise<void> => {
    switch (job.kind) {
      case "slack-unfurl": {
        await set(unfurlSlackArtifactLinks$, job, signal);
        return;
      }
      case "slack-sharing-prompt": {
        await set(promptSlackArtifactChannelSharing$, job, signal);
        return;
      }
      case "agentphone-queue": {
        return await set(scheduleAgentPhoneChannelChat$, job, signal);
      }
      case "teams-queue": {
        return await set(scheduleTeamsChannelChat$, job, signal);
      }
      case "telegram-queue": {
        return await set(scheduleTelegramChannelChat$, job, signal);
      }
      case "slack-ingress":
      case "feishu-ingress":
      case "discord-ingress": {
        return await set(deliverIngressWake$, job, signal);
      }
    }
  },
);

export const dispatchContinuation$ = command(
  async ({ set }, job: ApiContinuation, signal: AbortSignal): Promise<void> => {
    signal.throwIfAborted();
    switch (job.kind) {
      case "terminal-delivery":
      case "terminal-settlement": {
        return await set(dispatchTerminalTask$, job, signal);
      }
      case "runner-cancel": {
        // Cancellation is already durable. The Runner also reads the saved
        // mode, so the realtime notification is only a wake-up hint.
        await tapError(
          set(
            publishCancelToRunnerGroup$,
            job.runnerGroup,
            job.runId,
            job.mode,
          ),
          (error) => {
            L.error("Failed to publish cancel to runner group", {
              runId: job.runId,
              runnerGroup: job.runnerGroup,
              error,
            });
          },
        );
        signal.throwIfAborted();
        return;
      }
      case "onboarding": {
        return await set(
          executeOnboardingRecommendationWork$,
          job,
          AbortSignal.any([
            signal,
            AbortSignal.timeout(ONBOARDING_RECOMMENDATION_WORK_TIMEOUT_MS),
          ]),
        );
      }
      case "normal-send": {
        return await set(publishEnqueuedNormalSend$, job, signal);
      }
      case "web-send-publication": {
        return await set(publishNormalSendChanges$, job, signal);
      }
      case "web-run-activation": {
        return await set(publishRunActivation$, job, signal);
      }
      case "template-usage": {
        return await set(publishTemplateUsage$, job, "queued-claim", signal);
      }
      case "warm-memory-archive": {
        return await set(warmMemoryArchive$, job, signal);
      }
      case "model-recovery": {
        return await set(continueIntegrationRecovery$, job, signal);
      }
      case "pick-org": {
        await set(pickOrgQueuedChatThreads$, job, signal);
        return;
      }
      case "workflow-input":
      case "pick-thread": {
        await joinAllInOrder(
          [
            job.kind === "workflow-input"
              ? set(publishEnqueuedWorkflowInput$, job, signal)
              : set(pickEnqueuedChatThread$, job, signal),
            set(notifyRunningChatRunOfPendingInput$, job.chatThreadId, signal),
          ],
          signal,
        );
        return;
      }
      case "launch-observations": {
        const input = { ...job, threadId: job.chatThreadId };
        await joinAllInOrder(
          [
            set(generateAndPersistChatThreadTitle$, input, signal),
            set(estimateLaunchedRun$, input, signal),
          ],
          signal,
        );
        return;
      }
      case "terminal-push": {
        return await set(runTerminalChatCallbackSideEffects$, job, signal);
      }
      default: {
        return await set(dispatchChannelTask$, job, signal);
      }
    }
  },
);
