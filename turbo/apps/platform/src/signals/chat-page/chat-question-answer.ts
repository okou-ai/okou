import type {
  UserMessageInputDocument,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import { parseChatOptionsSelectionMessage } from "@okouai/api-contracts/validators/chat-options";
import {
  formatElicitationIntentMessage,
  mcpElicitationFieldOptions,
  validateElicitationContent,
  type McpElicitationPayload,
  type McpElicitationResult,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  array,
  literal,
  object,
  record,
  string,
  unknown,
  uuid,
  type infer as zInfer,
} from "zod";
import { i18n } from "../../i18n/index.ts";
import type { ChatEvent } from "./chat-event-types.ts";
import type { ElicitationActionDescriptor } from "./elicitation-action-block.ts";
import { jsonParseOr } from "../utils.ts";

const answerSchema = object({
  type: literal("ai_question_answer"),
  elicitationId: uuid(),
  items: array(
    object({
      key: string(),
      question: string(),
      answers: array(string()),
    }),
  ).min(1),
});
export type ChatQuestionAnswer = zInfer<typeof answerSchema>;

// Keep the machine-readable response in agent context. Clients that predate
// this part can display, copy and share the adjacent plain-text transcript.
const PREFIX = "Okou question answer v1:\n";

export function answerText(answer: ChatQuestionAnswer): string {
  return answer.items
    .map(({ question, answers }) => {
      return [question, ...answers].join("\n");
    })
    .join("\n\n");
}

function questionAnswer(
  elicitationId: string,
  payload: McpElicitationPayload,
  result: McpElicitationResult,
): ChatQuestionAnswer {
  const items = Object.entries(payload.requestedSchema.properties).map(
    ([key, field]) => {
      const value =
        result.action === "accept" ? result.content[key] : undefined;
      const choices = mcpElicitationFieldOptions(field);
      const values =
        value === undefined ? [] : Array.isArray(value) ? value : [value];
      const answers = values.map((entry) => {
        if (typeof entry === "boolean") {
          return entry
            ? i18n.t(($) => {
                return $.chat.elicitation.yes;
              })
            : i18n.t(($) => {
                return $.chat.elicitation.no;
              });
        }
        return (
          choices?.find((choice) => {
            return choice.value === entry;
          })?.label ?? String(entry)
        );
      });
      return {
        key,
        question: field.title ?? key,
        answers: answers.length
          ? answers
          : [
              i18n.t(($) => {
                return $.chat.elicitation.skipped;
              }),
            ],
      };
    },
  );
  return { type: "ai_question_answer", elicitationId, items };
}

export function questionAnswerDocument(
  elicitationId: string,
  payload: McpElicitationPayload,
  result: McpElicitationResult,
): UserMessageInputDocument {
  const answer = questionAnswer(elicitationId, payload, result);
  return {
    version: 1,
    parts: [
      {
        type: "additional_info",
        text: PREFIX + JSON.stringify({ ...answer, ...result }),
      },
      { type: "text", text: answerText(answer) },
    ],
  };
}

export function readQuestionAnswer(
  context: UserMessagePart | undefined,
  text: string,
  original: ElicitationActionDescriptor | undefined,
): ChatQuestionAnswer | undefined {
  if (context?.type !== "additional_info" || !context.text.startsWith(PREFIX)) {
    return original && readTextReceipt(original, text);
  }
  const parsed = answerSchema.safeParse(
    jsonParseOr<unknown>(context.text.slice(PREFIX.length), null),
  );
  return parsed.success && answerText(parsed.data) === text
    ? parsed.data
    : undefined;
}

// Older callbacks stored only text. Require the matching request ID, the
// original schema and an exact round trip before replacing any user prose.
const receiptSchema = object({
  elicitationId: uuid(),
  action: literal(["accept", "decline"]),
  content: record(string(), unknown()).optional(),
});

function readTextReceipt(
  { requestId, payload }: ElicitationActionDescriptor,
  text: string,
): ChatQuestionAnswer | undefined {
  const json = /```json\n([^\n]+)\n```$/u.exec(text)?.[1];
  if (!json || "confirmation" in payload) {
    return;
  }
  const parsed = receiptSchema.safeParse(jsonParseOr<unknown>(json, null));
  if (!parsed.success || parsed.data.elicitationId !== requestId) {
    return;
  }
  let result: McpElicitationResult;
  if (parsed.data.action === "accept") {
    const validated = validateElicitationContent(
      payload.requestedSchema,
      parsed.data.content ?? {},
    );
    if (!validated.valid) {
      return;
    }
    result = { action: "accept", content: validated.content };
  } else {
    result = { action: "decline" };
  }
  const expected = formatElicitationIntentMessage({
    ...payload,
    elicitationId: requestId,
    ...result,
  });
  return text === expected
    ? questionAnswer(requestId, payload, result)
    : undefined;
}

export function readOptionsSelection(event: ChatEvent, text: string) {
  if (!text.includes('"optionId"')) {
    return;
  }
  return (
    parseChatOptionsSelectionMessage(text, event.id) ??
    (event.revokesEventId
      ? parseChatOptionsSelectionMessage(text, event.revokesEventId)
      : null)
  );
}

export function readOptionsAnswer(
  event: ChatEvent,
  context: UserMessagePart | undefined,
  text: string,
): ChatQuestionAnswer | undefined {
  if (context?.type !== "additional_info") {
    return;
  }
  const selection = readOptionsSelection(event, context.text);
  if (!selection) {
    return;
  }
  const { requestId, optionId, optionLabel } = selection;
  const suffix = `\n${optionLabel}`;
  if (!text.endsWith(suffix) || text.length === suffix.length) {
    return;
  }
  return {
    type: "ai_question_answer",
    elicitationId: requestId,
    items: [
      {
        key: optionId,
        question: text.slice(0, -suffix.length),
        answers: [optionLabel],
      },
    ],
  };
}
