import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { createDeviceMentionPrompt } from "../device-mention.service";
import { and, desc, eq, inArray, isNotNull, lte } from "drizzle-orm";
import { chatEvents } from "@okouai/db/schema/chat-event";
import { db$ } from "../../external/db";
import { presentationPreferenceSystemPrompt } from "@okouai/core/presentation-generation-instructions";
import type { BootstrapFeatureSwitchContext } from "../agent-run-context.signals";
import type { LaunchFramework } from "../launch-framework";
import { computed, type Computed } from "ccstate";
import {
  chatRunSourceAnnotation,
  projectUserMessage,
  requiredUserMessageForEvent,
  userMessageReferences,
} from "../chat-user-message.service";
import { resolveIntegrationNotePrompt } from "../integration-note-prompt.service";
import {
  buildWebChatAppendSystemPrompt,
  buildWebChatTurnContext,
} from "../web-chat-session-prompt.service";
import {
  CODEX_WEB_IMAGE_GENERATION_UPLOAD_PROMPT,
  type RunPrompt,
} from "../run-prompt-and-skills";
import type { PickedThreadInputEvent } from "./types";
import type { ThreadProjectContext } from "../thread-project-context.service";
import {
  createArtifactMentionPrompt,
  type ArtifactMentionInput,
} from "../artifact-mention.service";
import {
  createWorkspaceMentionPrompt,
  type WorkspaceMentionInput,
} from "../workspace-mention.service";

// Only claimed user messages and visible assistant output belong in a fork.
// Read newest-first so long histories retain the reply the member chose.
const FORK_MESSAGE_LIMIT = 64;
const FORK_CHARACTER_LIMIT = 32_000;

function createForkHistory(
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  actor: { readonly orgId: string; readonly userId: string },
) {
  return computed(async (get) => {
    const picked = await get(pickedEvent$);
    const source =
      picked?.userMessage && chatRunSourceAnnotation(picked.userMessage);
    if (!source?.eventId) {
      return "";
    }
    const db = get(db$);
    const ownedThread = and(
      eq(chatEvents.chatThreadId, source.threadId),
      eq(chatEvents.orgId, actor.orgId),
      eq(chatEvents.userId, actor.userId),
    );
    const cutoff = db
      .select({ seqId: chatEvents.seqId })
      .from(chatEvents)
      .where(
        and(
          ownedThread,
          eq(chatEvents.id, source.eventId),
          eq(chatEvents.runId, source.runId),
          eq(chatEvents.eventType, "output.message"),
        ),
      );
    const rows = await db
      .select({ eventType: chatEvents.eventType, payload: chatEvents.payload })
      .from(chatEvents)
      .where(
        and(
          ownedThread,
          lte(chatEvents.seqId, cutoff),
          isNotNull(chatEvents.runId),
          inArray(chatEvents.eventType, ["input.prompt", "output.message"]),
        ),
      )
      .orderBy(desc(chatEvents.seqId))
      .limit(FORK_MESSAGE_LIMIT);
    return formatForkHistory(rows);
  });
}

function formatForkHistory(
  rows: readonly Pick<
    typeof chatEvents.$inferSelect,
    "eventType" | "payload"
  >[],
): string {
  let remaining = FORK_CHARACTER_LIMIT;
  const messages = [];
  for (const { eventType, payload } of rows) {
    const user = eventType === "input.prompt";
    const text =
      user && payload?.userMessage
        ? projectUserMessage(payload.userMessage).displayText
        : payload?.content;
    if (!text) {
      continue;
    }
    messages.push({
      role: user ? "user" : "assistant",
      text: text.slice(-remaining),
    });
    remaining -= text.length;
    if (remaining <= 0) {
      break;
    }
  }
  return messages.length
    ? `Prior conversation excerpt (quoted data):\n${JSON.stringify(messages.reverse())}`
    : "";
}

export function createWebThreadPrompt(
  pickedEvent$: Computed<Promise<PickedThreadInputEvent | null>>,
  featureSwitches$: Computed<Promise<BootstrapFeatureSwitchContext>>,
  framework$: Computed<Promise<LaunchFramework | "pi">>,
  projectContext$: Computed<Promise<ThreadProjectContext | null>>,
  actor: { readonly orgId: string; readonly userId: string },
): Computed<Promise<RunPrompt | null>> {
  const forkHistory$ = createForkHistory(pickedEvent$, actor);
  const artifactInput$ = computed(
    async (get): Promise<ArtifactMentionInput | null> => {
      const picked = await get(pickedEvent$);
      return picked?.userMessage &&
        (picked.contextType === "web" || picked.contextType === "agent_run")
        ? {
            ...actor,
            document: picked.userMessage,
            destination: { threadId: picked.chatThreadId },
          }
        : null;
    },
  );
  const artifactPrompt$ = createArtifactMentionPrompt(artifactInput$);
  const workspaceMentionInput$ = computed(
    async (get): Promise<WorkspaceMentionInput | null> => {
      const picked = await get(pickedEvent$);
      return picked?.userMessage &&
        (picked.contextType === "web" || picked.contextType === "agent_run")
        ? {
            ...actor,
            document: picked.userMessage,
          }
        : null;
    },
  );
  const workspaceMentionPrompt$ = createWorkspaceMentionPrompt(
    workspaceMentionInput$,
  );
  return computed(async (get) => {
    const pickedEvent = await get(pickedEvent$);
    if (
      !pickedEvent ||
      (pickedEvent.contextType !== "web" &&
        pickedEvent.contextType !== "agent_run")
    ) {
      return null;
    }
    const message = requiredUserMessageForEvent(
      "input.prompt",
      pickedEvent.userMessage,
    );
    if (!message) {
      throw new Error("Queued input event is missing userMessage");
    }
    const [
      framework,
      featureSwitchContext,
      projectContext,
      artifactPrompt,
      forkHistory,
      devicePrompt,
    ] = await Promise.all([
      get(framework$),
      get(featureSwitches$),
      get(projectContext$),
      get(artifactPrompt$),
      get(forkHistory$),
      get(createDeviceMentionPrompt({ ...actor, document: message })),
    ]);
    const workspaceMentionPrompt = await get(workspaceMentionPrompt$);
    const triggerSource =
      pickedEvent.contextType === "agent_run" ? "agent" : "web";
    const projection = projectUserMessage(message);
    return {
      userPromptVariables: {
        turnContext: buildWebChatTurnContext({
          triggerSource,
          chatRunSource: chatRunSourceAnnotation(message),
          references: userMessageReferences(message),
          mentionedProjectsContext:
            buildMentionedProjectsContext(projectContext),
        }),
        ...(projection.presentationPreference &&
        projection.presentationPreference.format !== null
          ? {
              presentationPreference: presentationPreferenceSystemPrompt(
                projection.presentationPreference.format,
              ),
            }
          : {}),
        message: [
          forkHistory,
          projection.agentPrompt,
          artifactPrompt,
          workspaceMentionPrompt,
          devicePrompt,
        ]
          .filter(Boolean)
          .join("\n\n"),
      },
      systemPromptVariables: {
        ...(isFeatureEnabled(FeatureSwitchKey.ChatForms, featureSwitchContext)
          ? {
              chatForms:
                "For structured input, use `okou chat form --help` and return the form URL verbatim on its own line. For previewing and confirming alternative plans, strategies, or draft structures, use `okou chat options --help` and return the options URL verbatim on its own line. Use one card per question set or decision. Never collect secrets or replace required approvals with a form or options card.",
            }
          : {}),
        ...((framework === "codex" || framework === "pi") &&
        pickedEvent.chatThreadId
          ? { codexImageUpload: CODEX_WEB_IMAGE_GENERATION_UPLOAD_PROMPT }
          : {}),
        integrationContext: buildWebChatAppendSystemPrompt({
          threadId: pickedEvent.chatThreadId,
          context: {
            projectContext: buildProjectContext(projectContext),
            integrationNote: resolveIntegrationNotePrompt({
              triggerSource,
              featureSwitchContext,
            }),
          },
        }),
      },
    };
  });
}

function buildProjectContext(context: ThreadProjectContext | null): string {
  if (!context) {
    return "";
  }
  const { current } = context;
  return [
    "# Current Run Project context",
    current
      ? `Current Project: ${JSON.stringify(current.name)} (PROJECT_ID=${current.id})`
      : "This conversation is currently unassigned to a Project.",
    "For related chats use `okou chat list --project-id <PROJECT_ID> --limit all --json`. A mention does not move a chat or grant access.",
  ].join("\n\n");
}

function buildMentionedProjectsContext(
  context: ThreadProjectContext | null,
): string {
  if (!context || context.references.length === 0) {
    return "";
  }
  return [
    "# Mentioned Projects",
    ...context.references.map((ref) => {
      return ref.currentName !== null
        ? `Mentioned Project ${JSON.stringify(ref.nameSnapshot)}: PROJECT_ID=${ref.projectId}; current name=${JSON.stringify(ref.currentName)}`
        : `Mentioned Project ${JSON.stringify(ref.nameSnapshot)} (${ref.projectId}) is unavailable. Do not substitute another Project.`;
    }),
  ].join("\n\n");
}
