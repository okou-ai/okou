import {
  buildElicitationActionUrl,
  ElicitationUrlTooLongError,
  MCP_ELICITATION_MAX_FIELDS,
  MCP_ELICITATION_MAX_OPTIONS,
  mcpElicitationRequestedSchema,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import { v5 as uuidv5 } from "uuid";
import { array, strictObject, string } from "zod";
import { env } from "../../lib/env";
import { safeSync } from "../utils";
import { assistantEventIdForRunEvent } from "./assistant-event-id";

const questionsSchema = array(
  strictObject({
    title: string().trim().min(1),
    options: array(string().trim().min(1))
      .min(1)
      .max(MCP_ELICITATION_MAX_OPTIONS)
      .nullish(),
  }),
)
  .min(1)
  .max(MCP_ELICITATION_MAX_FIELDS);

// Preserve the complete text rendering if no question offers structured choices
// or any question cannot fit the card.
export function codexQuestionFormUrl(
  threadId: string,
  runId: string,
  runEventId: string,
  questions: readonly unknown[],
): string | undefined {
  const parsed = questionsSchema.safeParse(questions);
  if (
    !parsed.success ||
    !parsed.data.some((question) => {
      return Array.isArray(question.options);
    })
  ) {
    return undefined;
  }
  const properties = Object.fromEntries(
    parsed.data.map(({ title, options }, index) => {
      return [
        `q${index + 1}`,
        { type: "string", title, ...(options ? { enum: options } : {}) },
      ];
    }),
  );
  const schema = mcpElicitationRequestedSchema.safeParse({
    type: "object",
    properties,
    required: Object.keys(properties),
  });
  if (!schema.success) {
    return undefined;
  }

  // The form ID becomes the user's input event ID. Keep it stable across
  // webhook redelivery and distinct from the original assistant message.
  const requestId = uuidv5(
    "chat-form",
    assistantEventIdForRunEvent(runId, runEventId),
  );
  const result = safeSync(() => {
    return buildElicitationActionUrl({
      origin: env("APP_URL"),
      threadId,
      requestId,
      payload: {
        v: 1,
        message: "Answer below or reply in chat with your own response.",
        requestedSchema: schema.data,
      },
    });
  });
  if ("ok" in result) {
    return result.ok;
  }
  if (result.error instanceof ElicitationUrlTooLongError) {
    return undefined;
  }
  throw result.error;
}
