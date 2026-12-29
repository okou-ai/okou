import { env } from "../../lib/env";
import type { ChatQueueWaitReason } from "./chat-queue-wait-reason";

export type QueueNoticeFormat = "text" | "markdown";

/**
 * The one wait notice integrations send after enqueueing a chat input.
 * Only an org at its concurrent run limit is worth telling: a busy thread
 * runs or steers the input after the current work, and a rejection is delivered by the admission failure path.
 */
export function chatQueueWaitNotice(
  reason: ChatQueueWaitReason,
  format: QueueNoticeFormat,
): string | null {
  if (reason !== "org-full") {
    return null;
  }
  const message =
    "All Okou Computers are busy. Your task is queued and will start automatically when one is available.";
  const url = new URL("/?pnl_type=queue", env("APP_URL")).href;
  return format === "markdown"
    ? `${message}\n\n[View computers](${url})`
    : `${message}\nView computers: ${url}`;
}
