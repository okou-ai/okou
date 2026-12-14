import { command } from "ccstate";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { tapError } from "../utils";
import { logger } from "../../lib/log";
import { env } from "../../lib/env";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import type { ChatQueueWaitReason } from "./chat-queue-wait-reason";

const L = logger("ChatQueueWaitNotice");

export const CHAT_QUEUE_ORG_FULL_NOTICE =
  "All cloud computers are busy. Your task is queued and will start automatically when a cloud computer becomes available.";

/**
 * The one wait notice integrations send after enqueueing a chat input.
 * Only an org at its concurrent run limit is worth telling: a busy thread
 * runs or steers the input after the current work, and a rejection is delivered by the admission failure path.
 */
export const chatQueueWaitNotice$ = command(
  async (
    { set },
    reason: ChatQueueWaitReason,
    orgId: string,
    userId: string,
    signal: AbortSignal,
  ): Promise<string | null> => {
    if (reason !== "org-full") {
      return null;
    }
    // A failed beta lookup must never interrupt an already queued request.
    const context = await tapError(
      set(loadUserFeatureSwitchContext$, orgId, userId, signal),
      (error) => {
        L.warn("Could not load queue notice preferences", { error });
      },
    );
    signal.throwIfAborted();
    if (!context || !isFeatureEnabled(FeatureSwitchKey.Computers, context)) {
      return CHAT_QUEUE_ORG_FULL_NOTICE;
    }
    return `All Okou Computers are busy. Your task is queued and will start automatically when one is available.\nView computers: ${new URL("/computers", env("APP_URL")).href}`;
  },
);
