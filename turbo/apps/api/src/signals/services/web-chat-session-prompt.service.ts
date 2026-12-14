import { buildCurrentThreadContext } from "./chat-thread-prompt";
import { CONVERSATION_GUIDANCE } from "../../lib/conversation-guidance";
import type {
  ChatRunSourceAnnotation,
  UserMessageReferences,
} from "./chat-user-message.service";

export interface WebChatSessionPromptContext {
  readonly projectContext: string;
  readonly integrationNote: string;
}

export interface WebChatTurnPromptContext {
  readonly triggerSource: "web" | "agent";
  readonly chatRunSource: ChatRunSourceAnnotation | null;
  readonly references: UserMessageReferences;
  readonly mentionedProjectsContext: string;
}

function buildWebChatPrompt(integrationNote: string): string {
  return [
    CONVERSATION_GUIDANCE,
    "# Current Integration\nYou are currently running inside: Web",
    "You are communicating with the user through the web chat UI.",
    integrationNote,
  ]
    .filter((part) => {
      return part.length > 0;
    })
    .join("\n\n");
}

/**
 * Agents and chat threads the user linked in the current message. The links
 * only carry IDs, so this states that delegated work does not report back and
 * points at the event-driven alternative to polling for its result.
 */
function buildReferencesContext(references: UserMessageReferences): string {
  if (references.chatThreads.length === 0) {
    return "";
  }
  return [
    "# Referenced conversations",
    "",
    "The current message links:",
    ...references.chatThreads.map((thread) => {
      return `- Chat thread ${JSON.stringify(thread.titleSnapshot)}: CHAT_THREAD_ID=${thread.threadId}`;
    }),
    "",
    "Work sent to another chat with `okou chat send` runs independently and does not report back here. Use an authorized chat-run-finished Workflow automation when completion notifications are needed.",
  ].join("\n");
}

/**
 * Provenance for a run whose prompt references an agent run in another chat
 * thread. The source coordinates let the run inspect the originating context,
 * while the trigger source distinguishes a human Forward from agent delegation.
 *
 * These are facts about how the run was created, not instructions about what
 * to do with them. What the run needs from the source thread depends on the
 * message, so the commands are listed and the choice is left to the run.
 */
function buildChatRunSourceContext(
  source: ChatRunSourceAnnotation,
  triggerSource: "web" | "agent",
): string {
  if (source.eventId) {
    return [
      "# This Run's Trigger",
      "The user forked this chat at a specific assistant reply. Use the supplied conversation excerpt as prior context, excluding any later source messages.",
      `- SOURCE_THREAD_ID: ${source.threadId}`,
      `- SOURCE_RUN_ID: ${source.runId}`,
      `- SOURCE_EVENT_ID: ${source.eventId}`,
    ].join("\n");
  }
  const triggerDescription =
    triggerSource === "web"
      ? "The message this run was created for was sent by a person who forwarded selected content from an agent run in another chat thread."
      : "The message this run was created for was sent by an agent run in another chat thread. A person did not type it here.";
  const carriedContextDescription =
    triggerSource === "web"
      ? "The message text contains the forwarded selection and any feedback that person chose to add. The source run's own instructions, surrounding conversation, and other findings stayed in the source thread and are not part of the message."
      : "The message text is everything that run chose to carry across the thread boundary. Its own instructions, the conversation it came from, and whatever it already found stayed in the source thread and are not part of the message.";
  return [
    "# This Run's Trigger",
    "",
    triggerDescription,
    "",
    `- SOURCE_RUN_ID: ${source.runId}`,
    `- SOURCE_THREAD_ID: ${source.threadId}`,
    `- SOURCE_THREAD_TITLE: ${source.titleSnapshot}`,
    "",
    carriedContextDescription,
    "",
    "Reading the source, each through OKOU_TOKEN:",
    `- \`okou chat messages --thread-id ${source.threadId} --output-dir /tmp/okou-chat-history\` synchronizes the source thread's raw snapshot and hot events into \`/tmp/okou-chat-history/${source.threadId}/\`; use \`rg -n '"seqId":<SEQ_ID>' /tmp/okou-chat-history/${source.threadId}/\` to inspect an event (chat-event:read)`,
    `- \`okou chat get --thread-id ${source.threadId}\` prints its title and model (chat-thread:read)`,
    `- \`okou search "${source.runId}" --source agent-session\` prints the local Claude Code, Codex, and Antigravity session-file locations in this sandbox (without searching files automatically or fetching remote history) so you can inspect any locally available files directly`,
    "",
    `This run's output is appended to this thread, where the user reads it. Nothing carries it back to the source run. \`okou chat send --thread-id ${source.threadId}\` posts a new message into the source thread, which starts a run there.`,
  ].join("\n");
}

export function buildWebChatAppendSystemPrompt(args: {
  readonly threadId: string;
  readonly context: WebChatSessionPromptContext;
}): string {
  return [
    buildWebChatPrompt(args.context.integrationNote),
    buildCurrentThreadContext(args.threadId),
    args.context.projectContext,
  ]
    .filter((part) => {
      return part.length > 0;
    })
    .join("\n\n");
}

export function buildWebChatTurnContext(
  context: WebChatTurnPromptContext,
): string {
  return [
    buildReferencesContext(context.references),
    context.chatRunSource
      ? buildChatRunSourceContext(context.chatRunSource, context.triggerSource)
      : "",
    context.mentionedProjectsContext,
  ]
    .filter((part) => {
      return part.length > 0;
    })
    .join("\n\n");
}
