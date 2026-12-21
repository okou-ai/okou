import type {
  UserMessageInputDocument,
  UserMessagePart,
} from "@okouai/api-contracts/contracts/chat-threads";
import {
  formatChatOptionsSelectionMessage,
  parseChatOptionsSelectionMessage,
} from "@okouai/api-contracts/validators/chat-options";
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
  if (!json) {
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

// Options formerly put the entire callback in the visible text. Check the
// event identity and round-trip the receipt before replacing any user prose.
export function readOptionsReceipt(event: ChatEvent) {
  if (
    event.eventType !== "input.prompt" &&
    event.eventType !== "input.rejected"
  ) {
    return;
  }
  const message = optionMessage(event.userMessage.parts);
  if (!message) {
    return;
  }
  const { receipt, transcript } = message;
  const selection =
    parseChatOptionsSelectionMessage(receipt, event.id) ??
    (event.revokesEventId &&
      parseChatOptionsSelectionMessage(receipt, event.revokesEventId));
  if (!selection) {
    return;
  }
  const { requestId, optionId, optionLabel } = selection;
  const title =
    transcript === undefined
      ? legacyOptionTitle(receipt, optionLabel)
      : transcript.slice(0, -optionLabel.length - 1);
  if (
    !title ||
    formatChatOptionsSelectionMessage({ ...selection, title }) !== receipt
  ) {
    return;
  }
  const answer: ChatQuestionAnswer = {
    type: "ai_question_answer",
    elicitationId: requestId,
    items: [{ key: optionId, question: title, answers: [optionLabel] }],
  };
  if (transcript !== undefined && answerText(answer) !== transcript) {
    return;
  }
  return { selection, answer };
}

function optionMessage(parts: readonly UserMessagePart[]) {
  const [first, second] = parts;
  const context = first?.type === "additional_info" ? first : undefined;
  const body = context ? second : first;
  if (body?.type !== "text") {
    return;
  }
  const receipt = context?.text ?? body.text;
  // The server appends run context. Never consume extra user-authored text.
  if (
    !receipt.startsWith('Selected "') ||
    parts.some((part) => {
      return part !== body && part.type === "text";
    })
  ) {
    return;
  }
  return { receipt, transcript: context ? body.text : undefined };
}

// The label itself may contain quotes or "for". Only the JSON label
// identifies where the title starts in a legacy callback.
function legacyOptionTitle(receipt: string, label: string): string {
  const prefix = `Selected "${label.replace(/\s+/gu, " ")}" for "`;
  const heading = receipt.split("\n", 1)[0]!;
  return heading.slice(prefix.length, -2);
}
