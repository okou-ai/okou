import { HttpResponse } from "msw";
import {
  array,
  literal,
  number,
  object,
  record,
  string,
  enum as zEnum,
  unknown as zUnknown,
} from "zod";

export const OPENROUTER_URL = "https://openrouter.ai/api/v1/chat/completions";
export const openRouterTextRequestSchema = object({
  model: string(),
  messages: array(
    object({ role: zEnum(["system", "assistant", "user"]), content: string() }),
  ),
  max_tokens: number().int().positive(),
  temperature: number().optional(),
  reasoning: object({
    effort: zEnum(["minimal", "low"]),
    exclude: literal(true),
  }),
  response_format: object({
    type: literal("json_schema"),
    json_schema: object({ schema: record(string(), zUnknown()) }),
  }).optional(),
});

export function openRouterTextRequest(value: unknown) {
  return openRouterTextRequestSchema.parse(value);
}

export function openRouterTextResponse(text: string, finish = "stop") {
  return HttpResponse.json({
    choices: [
      { finish_reason: finish, message: { role: "assistant", content: text } },
    ],
    usage: {
      prompt_tokens: 120,
      completion_tokens: 60,
      completion_tokens_details: { reasoning_tokens: 10 },
    },
  });
}

export interface OpenRouterVoiceRequest {
  readonly model: string;
  readonly messages: readonly [
    { readonly role: "system"; readonly content: string },
    {
      readonly role: "user";
      readonly content: readonly {
        readonly type: string;
        readonly text?: string;
        readonly input_audio?: {
          readonly format: string;
          readonly data: string;
        };
      }[];
    },
  ];
  readonly reasoning: { readonly effort: string };
  readonly max_tokens: number;
  readonly temperature: number;
  readonly response_format: {
    readonly json_schema: {
      readonly schema: { readonly required: readonly string[] };
    };
  };
}
