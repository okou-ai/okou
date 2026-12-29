import { GMAIL_MCP_ENDPOINT } from "@okouai/connectors/connector-catalog/artifacts/tool-policy";
import { callWorkspaceMcp } from "./google-workspace-mcp";

export function callGmailMcp(
  accessToken: string,
  name:
    "get_draft" | "get_message" | "trash_message" | "send_message" | "forward",
  input: object,
  replay: object,
  signal: AbortSignal,
) {
  return callWorkspaceMcp(
    { endpoint: GMAIL_MCP_ENDPOINT, accessToken },
    name,
    input,
    replay,
    signal,
  );
}
