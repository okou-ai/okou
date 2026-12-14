import { command } from "ccstate";
import { literal, object, string, enum as zEnum } from "zod";
import {
  MODEL_RECOVERY_ACTION,
  MODEL_RECOVERY_STALE,
  modelRecoveryStateSchema,
} from "./integration-model-recovery.service";
import {
  loadIntegrationModelRecoveryChoices$,
  saveAndContinueIntegrationModelChoice$,
} from "./integration-recovery-continuation.service";

const invokeSchema = object({
  type: literal("invoke"),
  name: zEnum(["task/fetch", "task/submit"]),
  from: object({
    id: string().min(1),
    aadObjectId: string().min(1).optional(),
  }),
  conversation: object({ id: string().min(1) }),
  channelData: object({ tenant: object({ id: string().min(1) }) }),
  value: object({
    data: object({
      action: literal(MODEL_RECOVERY_ACTION),
      eventId: string(),
    }).passthrough(),
  }),
});
const submitSchema = modelRecoveryStateSchema.extend({
  model: string().min(1),
});

/** The Bot Framework token is verified by the owning route before this call. */
export const handleTeamsModelRecovery$ = command(
  async (
    { set },
    body: unknown,
    signal: AbortSignal,
  ): Promise<Response | null> => {
    const parsed = invokeSchema.safeParse(body);
    if (!parsed.success) {
      return null;
    }
    const activity = parsed.data;
    const recovery = await set(
      loadIntegrationModelRecoveryChoices$,
      {
        channel: "teams",
        eventId: activity.value.data.eventId,
        platformUserId: activity.from.id,
        aadObjectId: activity.from.aadObjectId,
        conversationId: activity.conversation.id,
        workspaceId: activity.channelData.tenant.id,
      },
      signal,
    );
    if (!recovery) {
      return Response.json({
        task: { type: "message", value: MODEL_RECOVERY_STALE },
      });
    }
    if (activity.name === "task/submit") {
      const selection = submitSchema.safeParse(activity.value.data);
      const message = selection.success
        ? await set(
            saveAndContinueIntegrationModelChoice$,
            {
              ...recovery,
              model: selection.data.model,
              expectedModelState: selection.data,
            },
            signal,
          )
        : MODEL_RECOVERY_STALE;
      return Response.json({ task: { type: "message", value: message } });
    }
    return Response.json({
      task: {
        type: "continue",
        value: {
          title: "Switch model",
          height: "medium",
          width: "medium",
          card: {
            contentType: "application/vnd.microsoft.card.adaptive",
            content: {
              type: "AdaptiveCard",
              version: "1.4",
              body: [
                {
                  type: "TextBlock",
                  text: `Current model: ${recovery.currentModelLabel}. This changes only this conversation and automatically continues your previous request.`,
                  wrap: true,
                },
                {
                  type: "Input.ChoiceSet",
                  id: "model",
                  label: "Model",
                  isRequired: true,
                  errorMessage: "Select a model",
                  choices: recovery.choices.map((choice) => {
                    return {
                      title: `${choice.label} — ${choice.description}`,
                      value: choice.value,
                    };
                  }),
                  value: recovery.selectedModel,
                },
              ],
              actions: [
                {
                  type: "Action.Submit",
                  title: "Save",
                  data: {
                    action: MODEL_RECOVERY_ACTION,
                    eventId: recovery.eventId,
                    selectedModel: recovery.selectedModel,
                    updatedAt: recovery.updatedAt,
                  },
                },
                {
                  type: "Action.OpenUrl",
                  title: "Open conversation",
                  url: recovery.url,
                },
              ],
            },
          },
        },
      },
    });
  },
);
