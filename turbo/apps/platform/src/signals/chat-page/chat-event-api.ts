import {
  captureSuggestionCard,
  type SuggestionDirection,
} from "../../lib/posthog.ts";
import { suggestionFeedbacks } from "@okouai/api-contracts/contracts/suggestion-context";
import { chatEventsContract } from "@okouai/api-contracts/client/chat-event-send";
import type { ChatEventSendBody } from "@okouai/api-contracts/contracts/chat-threads";
import { accept } from "../../lib/accept.ts";
import type { ApiClientFactory } from "../api-client.ts";
export async function sendChatEvent(
  createClient: ApiClientFactory,
  body: ChatEventSendBody,
  signal: AbortSignal,
  direction?: SuggestionDirection,
): Promise<boolean> {
  const result = await accept(
    createClient(chatEventsContract).send({
      body,
      fetchOptions: { signal },
    }),
    "suggestionPreset" in body && body.suggestionPreset ? [201, 409] : [201],
    signal,
  );
  if (result.status === 409) {
    if (result.body.error.code === "SUGGESTION_PRESET_UNAVAILABLE") {
      return false;
    }
    return accept(Promise.resolve(result), [201], signal);
  }
  if (
    direction &&
    "userMessage" in body &&
    body.userMessage &&
    (direction.direction_type === "preset" ||
      suggestionFeedbacks(body.userMessage).some(({ context }) => {
        return context.suggestionId === direction.suggestion_id;
      }))
  ) {
    captureSuggestionCard(
      {
        eventName: "suggestion_card_message_sent",
        properties: direction,
      },
      body.clientEventId,
    );
  }
  return true;
}
