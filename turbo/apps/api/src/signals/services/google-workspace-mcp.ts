import { readBoundedResponseText } from "../utils";
import { randomUUID } from "node:crypto";
import { HttpStatusError } from "@okouai/connectors/accept";
import { GMAIL_MCP_ENDPOINT } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { DRIVE_MCP_ENDPOINT } from "./google-workspace-access";
import { array, boolean, literal, object, string, unknown } from "zod";

export const workspacePromptSchema = object({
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

// Only trusted server actions use this transport. The caller owns credential
// selection and confirmation. Never follow redirects or retry uncertain writes.
export async function callWorkspaceMcp(
  {
    endpoint,
    accessToken,
  }: {
    readonly endpoint: typeof GMAIL_MCP_ENDPOINT | typeof DRIVE_MCP_ENDPOINT;
    readonly accessToken: string;
  },
  name: string,
  input: object,
  replay: object,
  signal: AbortSignal,
) {
  const id = randomUUID();
  const version = "2026-07-28";
  const method = "tools/call";
  const response = await fetch(endpoint, {
    redirect: "manual",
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
  const body =
    endpoint === DRIVE_MCP_ENDPOINT
      ? await readBoundedResponseText(response, 16 * 1024 * 1024, signal)
      : { kind: "text" as const, text: await response.text() };
  if (body.kind !== "text") {
    throw new Error("Workspace response exceeds the supported size");
  }
  const { text } = body;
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
  throw new Error("No matching Google Workspace MCP result");
}
