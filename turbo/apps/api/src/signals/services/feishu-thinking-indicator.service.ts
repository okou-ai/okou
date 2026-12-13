import { command } from "ccstate";
import { logger } from "../../lib/log";
import {
  feishuReactionCreationUrl,
  loadFeishuInstallationContext$,
  parseFeishuReactionCreationResponse,
  readFeishuResponseJson,
} from "../external/feishu-client";
import { tapError } from "../utils";

const feishuDispatchL = logger("FeishuDispatch");
const FEISHU_THINKING_EMOJI = "Typing";

export const addFeishuThinkingReaction$ = command(
  async (
    { set },
    message: { readonly installationId: string; readonly messageId: string },
    signal: AbortSignal,
  ): Promise<string | undefined> => {
    const createdReactionId = await tapError(
      (async () => {
        const { token, apiOrigin, providerName } = await set(
          loadFeishuInstallationContext$,
          { installationId: message.installationId, useWriteDb: true },
          signal,
        );
        const response = fetch(
          feishuReactionCreationUrl(apiOrigin, message.messageId),
          {
            method: "POST",
            headers: {
              authorization: `Bearer ${token}`,
              "content-type": "application/json; charset=utf-8",
            },
            body: JSON.stringify({
              reaction_type: { emoji_type: FEISHU_THINKING_EMOJI },
            }),
          },
        );
        return parseFeishuReactionCreationResponse(
          await readFeishuResponseJson(response, providerName),
          providerName,
        );
      })(),
      (error) => {
        feishuDispatchL.warn("Failed to set Feishu thinking indicator", {
          error,
          messageId: message.messageId,
        });
      },
    );
    signal.throwIfAborted();
    return createdReactionId;
  },
);
