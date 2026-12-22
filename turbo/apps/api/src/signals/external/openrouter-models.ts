import { array, object, string, unknown as zUnknown } from "zod";
import { safeJsonParse } from "../utils";

export const OPENROUTER_TEXT_MODEL = "google/gemini-3.1-flash-lite";
export const OPENROUTER_FOLLOWUP_MODEL = "google/gemini-3.8-flash";
export type AuxiliaryModel =
  typeof OPENROUTER_TEXT_MODEL | typeof OPENROUTER_FOLLOWUP_MODEL;

export function openRouterChat(key: string, body: string, signal: AbortSignal) {
  return fetch(openRouterChatRequest(key, body, signal));
}

export function openRouterChatRequest(
  key: string,
  body: string,
  signal: AbortSignal,
): Request {
  const request = new Request("https://openrouter.ai/api/v1/chat/completions", {
    method: "POST",
    headers: {
      Authorization: `Bearer ${key}`,
      "Content-Type": "application/json",
    },
    body,
    signal,
  });
  // Strip visitor location before handoff. The receiving edge can add its own headers.
  request.headers.delete("cf-region");
  request.headers.delete("cf-region-code");
  request.headers.delete("cf-ipcountry");
  return request;
}

export function mediaPart({
  mimeType,
  data,
}: {
  mimeType: string;
  data: string;
}) {
  if (mimeType.startsWith("audio/")) {
    const format =
      mimeType === "audio/mpeg"
        ? "mp3"
        : mimeType === "audio/mp4"
          ? "m4a"
          : mimeType.slice(6).replace(/^x-/, "");
    return { type: "input_audio", input_audio: { data, format } };
  }
  const url = `data:${mimeType};base64,${data}`;
  if (mimeType === "application/pdf") {
    return {
      type: "file",
      file: { filename: "attachment.pdf", file_data: url },
    };
  }
  return mimeType.startsWith("video/")
    ? { type: "video_url", video_url: { url } }
    : { type: "image_url", image_url: { url } };
}

const responseSchema = object({
  model: zUnknown().optional(),
  usage: zUnknown().optional(),
  choices: array(
    object({
      finish_reason: string(),
      message: object({
        content: string().nullish(),
        tool_calls: array(zUnknown()).nullish(),
        refusal: string().nullish(),
      }),
    }),
  ).length(1),
});

export function parseChatCompletion(body: string) {
  const parsed = responseSchema.safeParse(safeJsonParse(body));
  if (!parsed.success) {
    return;
  }
  const choice = parsed.data.choices[0];
  if (!choice) {
    return;
  }
  return {
    model: parsed.data.model,
    usage: parsed.data.usage,
    finish: choice.finish_reason,
    text: choice.message.content?.trim(),
    refused:
      !!choice.message.refusal || choice.finish_reason === "content_filter",
    tools:
      !!choice.message.tool_calls?.length ||
      choice.finish_reason === "tool_calls",
  };
}
