import { array, object, string } from "zod";
import { openRouterChat } from "./openrouter-models";
import { safeJsonParse } from "../utils";

const chunk = object({
  choices: array(
    object({
      finish_reason: string().nullish(),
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
      max_tokens: 384,
      reasoning: { enabled: false },
      provider: { data_collection: "deny" },
    }),
    signal,
  );
}

// Forward only visible content. OpenRouter's SSE comments, request metadata,
// reasoning and provider diagnostics never cross the browser boundary.
export function previewTextStream(
  source: ReadableStream<Uint8Array>,
  handoff?: {
    inputId: string;
    eventId: string;
    settle: (text: string) => Promise<void>;
  },
) {
  let answer = "";
  let stopped = false;
  const encoder = new TextEncoder();
  let pending = "";
  let remaining = 300;
  return source.pipeThrough(new TextDecoderStream()).pipeThrough(
    new TransformStream<string, Uint8Array>({
      start(controller) {
        if (handoff) {
          controller.enqueue(
            encoder.encode(
              JSON.stringify({
                inputId: handoff.inputId,
                eventId: handoff.eventId,
              }) + "\n",
            ),
          );
        }
      },
      async transform(value, controller) {
        const lines = (pending + value).split("\n");
        pending = lines.pop()!;
        for (const line of lines) {
          if (!line.startsWith("data:")) {
            continue;
          }
          const data = line.slice(5).trim();
          if (data === "[DONE]") {
            await handoff?.settle(stopped ? answer : "");
            controller.terminate();
            return;
          }
          const part = chunk.safeParse(safeJsonParse(data));
          if (!part.success) {
            await handoff?.settle("");
            controller.error(new Error("Invalid instant preview"));
            return;
          }
          const choice = part.data.choices[0];
          if (choice?.finish_reason === "stop") {
            stopped = true;
          }
          const content = choice?.delta.content;
          if (!content) {
            continue;
          }
          const points = Array.from(content);
          const chars = points.slice(0, remaining);
          answer += chars.join("");
          controller.enqueue(
            encoder.encode(JSON.stringify(chars.join("")) + "\n"),
          );
          remaining -= chars.length;
          if (chars.length !== points.length) {
            await handoff?.settle("");
            controller.terminate();
            return;
          }
        }
      },
      async flush() {
        await handoff?.settle("");
      },
    }),
  );
}
