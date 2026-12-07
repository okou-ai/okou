import { chmod, mkdir, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";

import type { JSONObject } from "@modelcontextprotocol/client";
import type { McpConnector } from "@okouai/api-contracts/contracts/mcp-connectors";
import {
  mcpElicitationRequestedSchema,
  type McpElicitationRequestedSchema,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  discriminatedUnion,
  json,
  literal,
  object,
  record,
  string,
  uuid,
  enum as zEnum,
} from "zod";

type McpConnectorTarget = McpConnector["target"];

const MAX_ELICITATION_STATE_BYTES = 256 * 1024;
const ELICITATION_ID_SCHEMA = uuid();

const storedConnectorTargetSchema = discriminatedUnion("kind", [
  object({
    kind: literal("builtin"),
    connectorSlug: string().min(1).max(128),
  }).strict(),
  object({
    kind: literal("custom"),
    customConnectorId: uuid(),
  }).strict(),
]);

const storedMcpElicitationSchema = object({
  version: literal(1),
  requestId: uuid(),
  createdAt: string().min(1).max(64),
  connectorTarget: storedConnectorTargetSchema,
  toolName: string().min(1).max(256),
  arguments: record(string(), json()),
  protocolEra: zEnum(["modern", "legacy"]),
  requestKey: string().min(1).max(128),
  requestState: string()
    .max(64 * 1024)
    .optional(),
  requestedSchema: mcpElicitationRequestedSchema,
}).strict();

export interface StoredMcpElicitationRecord {
  readonly version: 1;
  readonly requestId: string;
  readonly createdAt: string;
  readonly connectorTarget: McpConnectorTarget;
  readonly toolName: string;
  readonly arguments: JSONObject;
  readonly protocolEra: "modern" | "legacy";
  readonly requestKey: string;
  readonly requestState?: string;
  readonly requestedSchema: McpElicitationRequestedSchema;
}

function resolveStoreDir(): string {
  return join(tmpdir(), "okou-mcp-elicitations");
}

function elicitationRecordPath(requestId: string): string {
  const parsed = ELICITATION_ID_SCHEMA.safeParse(requestId.trim());
  if (!parsed.success) {
    throw new Error("MCP elicitation ID must be a valid UUID");
  }
  return join(resolveStoreDir(), `${parsed.data.toLowerCase()}.json`);
}

export function connectorTargetsMatch(
  stored: McpConnectorTarget,
  actual: McpConnectorTarget,
): boolean {
  if (stored.kind !== actual.kind) {
    return false;
  }
  if (stored.kind === "builtin" && actual.kind === "builtin") {
    return stored.connectorSlug === actual.connectorSlug;
  }
  if (stored.kind === "custom" && actual.kind === "custom") {
    return (
      stored.customConnectorId.toLowerCase() ===
      actual.customConnectorId.toLowerCase()
    );
  }
  return false;
}

export async function savePendingMcpElicitation(
  recordData: StoredMcpElicitationRecord,
): Promise<void> {
  const dir = resolveStoreDir();
  const filePath = elicitationRecordPath(recordData.requestId);
  await mkdir(dir, { recursive: true, mode: 0o700 });
  await chmod(dir, 0o700);
  const serialized = JSON.stringify(recordData);
  if (Buffer.byteLength(serialized, "utf8") > MAX_ELICITATION_STATE_BYTES) {
    throw new Error("MCP elicitation state exceeds the 256 KiB limit");
  }
  await writeFile(filePath, serialized, { encoding: "utf8", mode: 0o600 });
  await chmod(filePath, 0o600);
}

export async function loadPendingMcpElicitation(
  requestId: string,
): Promise<StoredMcpElicitationRecord> {
  const filePath = elicitationRecordPath(requestId);
  let size: number;
  try {
    size = (await stat(filePath)).size;
  } catch {
    throw new Error(
      `Pending MCP elicitation "${requestId}" was not found. Start a fresh tool call if the previous prompt expired.`,
    );
  }
  if (size > MAX_ELICITATION_STATE_BYTES) {
    throw new Error("Stored MCP elicitation state exceeds the 256 KiB limit");
  }

  let raw: unknown;
  try {
    raw = JSON.parse(await readFile(filePath, "utf8"));
  } catch {
    throw new Error("Stored MCP elicitation state is invalid JSON");
  }

  const parsed = storedMcpElicitationSchema.safeParse(raw);
  if (!parsed.success) {
    throw new Error("Stored MCP elicitation state has an invalid schema");
  }
  return parsed.data;
}

export async function deletePendingMcpElicitation(
  requestId: string,
): Promise<void> {
  try {
    await rm(elicitationRecordPath(requestId), { force: true });
  } catch {
    // Cleanup is best-effort after tool execution completes.
  }
}
