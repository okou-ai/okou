import { channel } from "node:diagnostics_channel";
import { currentRequestRuntime } from "../../lib/request-runtime";

export const CHAT_LAUNCH_CHANNEL = "okou.chat.launch.v1";

export const DRIVE_UPLOAD_CHANNEL = "okou.chat.drive-upload.v1";
export function publishDriveUpload(actionId: string): void {
  channel(DRIVE_UPLOAD_CHANNEL).publish(actionId);
}

export const COMPLETION_PUSH_CHANNEL = "okou.chat.completion-push.v1";

export function publishCompletionPush(terminalEventId: string): void {
  channel(COMPLETION_PUSH_CHANNEL).publish(terminalEventId);
}

export function hasChatLaunchTail(): boolean {
  return currentRequestRuntime()?.chatLaunchTail === true;
}

// Cloudflare forwards these events even without a local subscriber. The only
// value visible to tracing tools is the already committed Run ID.
export function publishChatLaunch(runId: string): void {
  channel(CHAT_LAUNCH_CHANNEL).publish(runId);
}
