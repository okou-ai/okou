import { randomUUID } from "node:crypto";
import { HttpStatusError } from "@okouai/connectors/accept";
import { GMAIL_MCP_ENDPOINT } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { array, boolean, literal, object, string, unknown } from "zod";

export const gmailPromptSchema = object({
  resultType: literal("input_required"),
  requestState: string().min(1).max(65_536),
  inputRequests: object({
    approval_choice: object({
      method: literal("elicitation/create"),
      params: object({
        mode: literal("form").optional(),
        message: string(),
        requestedSchema: unknown(),
      }),
    }),
  }).strict(),
});

const resultSchema = object({
  isError: boolean().optional(),
  structuredContent: unknown().optional(),
  content: array(
    object({ type: string(), text: string().optional() }),
  ).optional(),
});

export function decodedResult(value: unknown) {
  const result = resultSchema.parse(value);
  if (result.isError) {
    return null;
  }
  if (result.structuredContent) {
    return result.structuredContent;
  }
  const text = result.content?.find((part) => {
    return part.type === "text";
  })?.text;
  return text ? (JSON.parse(text) as unknown) : null;
}

// Server-owned transport for Gmail operations that cannot expose approval
// state or credentials to a Run. No retries on ambiguous writes.
export async function callGmailMcp(
  accessToken: string,
  name: "get_draft" | "send_message" | "forward",
  input: object,
  replay: object,
  signal: AbortSignal,
) {
  const id = randomUUID();
  const version = "2026-07-28";
  const method = "tools/call";
  const response = await fetch(GMAIL_MCP_ENDPOINT, {
    ...(name === "forward" ? { redirect: "error" as const } : {}),
    method: "POST",
    signal: AbortSignal.any([signal, AbortSignal.timeout(30_000)]),
    headers: {
      Authorization: "Bearer " + accessToken,
      "Content-Type": "application/json",
      Accept: "application/json, text/event-stream",
      "MCP-Protocol-Version": version,
      "Mcp-Method": method,
      "Mcp-Name": name,
    },
    body: JSON.stringify({
      jsonrpc: "2.0",
      id,
      method,
      params: {
        ...replay,
        name,
        arguments: input,
        _meta: {
          "io.modelcontextprotocol/protocolVersion": version,
          "io.modelcontextprotocol/clientInfo": {
            name: "Okou",
            version: "1.0.0",
          },
          "io.modelcontextprotocol/clientCapabilities": {
            elicitation: { form: {} },
          },
        },
      },
    }),
  });
  if (!response.ok) {
    throw new HttpStatusError(response);
  }
  const text = await response.text();
  const frames = response.headers
    .get("content-type")
    ?.includes("text/event-stream")
    ? text.split(/\r?\n\r?\n/u).map((frame) => {
        return frame
          .split(/\r?\n/u)
          .filter((line) => {
            return line.startsWith("data:");
          })
          .map((line) => {
            return line.slice(5);
          })
          .join("\n");
      })
    : [text];
  for (const frame of frames) {
    if (!frame.trim()) {
      continue;
    }
    const parsed = object({
      id: literal(id),
      result: object({}).passthrough(),
    }).safeParse(JSON.parse(frame));
    if (parsed.success) {
      return parsed.data.result;
    }
  }
  throw new Error("No matching Gmail MCP result");
}
