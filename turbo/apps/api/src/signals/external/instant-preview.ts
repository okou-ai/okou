import { array, object, string } from "zod";
import { openRouterChat } from "./openrouter-models";
import { safeJsonParse } from "../utils";

export const INSTANT_SKIP = "<skip>";

const chunk = object({
  choices: array(
    object({
      delta: object({ content: string().nullish() }),
    }),
  ),
});

export function requestInstantPreview(
  key: string,
  messages: readonly { role: string; content: string }[],
  signal: AbortSignal,
) {
  return openRouterChat(
    key,
    JSON.stringify({
      model: "deepseek/deepseek-v4.1-flash-1214",
      messages,
      stream: true,
      stop: [INSTANT_SKIP],
      max_tokens: 384,
      reasoning: { enabled: false },
      provider: { data_collection: "deny" },
    }),
    signal,
  );
}

// Forward only visible content. OpenRouter's SSE comments, request metadata,
// reasoning and provider diagnostics never cross the browser boundary.
export function previewTextStream(source: ReadableStream<Uint8Array>) {
  const encoder = new TextEncoder();
  let pending = "";
  let remaining = 300;
  return source.pipeThrough(new TextDecoderStream()).pipeThrough(
    new TransformStream<string, Uint8Array>({
      transform(value, controller) {
        const lines = (pending + value).split("\n");
        pending = lines.pop()!;
        for (const line of lines) {
          if (!line.startsWith("data:")) {
            continue;
          }
          const data = line.slice(5).trim();
          if (data === "[DONE]") {
            controller.terminate();
            return;
          }
          const part = chunk.safeParse(safeJsonParse(data));
          if (!part.success) {
            controller.error(new Error("Invalid instant preview"));
            return;
          }
          const choice = part.data.choices[0];
          const content = choice?.delta.content;
          if (!content) {
            continue;
          }
          const points = Array.from(content);
          const chars = points.slice(0, remaining);
          controller.enqueue(
            encoder.encode(JSON.stringify(chars.join("")) + "\n"),
          );
          remaining -= chars.length;
          if (chars.length !== points.length) {
            controller.terminate();
            return;
          }
        }
      },
    }),
  );
}
