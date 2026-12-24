import { channel } from "node:diagnostics_channel";
import { currentRequestRuntime } from "../../lib/request-runtime";

export const CHAT_LAUNCH_CHANNEL = "okou.chat.launch.v1";

export function hasChatLaunchTail(): boolean {
  return currentRequestRuntime()?.chatLaunchTail === true;
}

// Cloudflare forwards these events even without a local subscriber. The only
// value visible to tracing tools is the already committed Run ID.
export function publishChatLaunch(runId: string): void {
  channel(CHAT_LAUNCH_CHANNEL).publish(runId);
}
