import { chmod, lstat, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";

import type { JSONObject } from "@modelcontextprotocol/client";
import type { McpConnector } from "@okouai/api-contracts/contracts/mcp-connectors";
import {
  MCP_ELICITATION_MAX_MESSAGE_LENGTH,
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
const MAX_REQUEST_STATE_LENGTH = 64 * 1024;
const ELICITATION_ID_SCHEMA = uuid();
const RESERVED_REQUEST_KEYS = new Set([
  "__proto__",
  "constructor",
  "prototype",
]);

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
  requestKey: string()
    .trim()
    .min(1)
    .max(128)
    .refine(
      (key) => {
        return !RESERVED_REQUEST_KEYS.has(key);
      },
      { message: "Reserved request key is not allowed" },
    ),
  requestState: string().max(MAX_REQUEST_STATE_LENGTH).optional(),
  message: string().trim().min(1).max(MCP_ELICITATION_MAX_MESSAGE_LENGTH),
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
  readonly message: string;
  readonly requestedSchema: McpElicitationRequestedSchema;
}

function resolveStoreDir(): string {
  const cacheHome =
    process.env.XDG_CACHE_HOME?.trim() || join(homedir(), ".cache");
  return join(cacheHome, "okou", "mcp-elicitations");
}

async function assertSafeOwnedDir(dir: string): Promise<void> {
  const stats = await lstat(dir);
  if (stats.isSymbolicLink() || !stats.isDirectory()) {
    throw new Error("MCP elicitation store directory is invalid");
  }
  const uid = process.getuid?.();
  if (uid !== undefined && stats.uid !== uid) {
    throw new Error(
      "MCP elicitation store directory is not owned by current user",
    );
  }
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
  const validated = storedMcpElicitationSchema.safeParse(recordData);
  if (!validated.success) {
    throw new Error("MCP elicitation state has an invalid schema");
  }
  const dir = resolveStoreDir();
  const filePath = elicitationRecordPath(validated.data.requestId);
  await mkdir(dir, { recursive: true, mode: 0o700 });
  await assertSafeOwnedDir(dir);
  await chmod(dir, 0o700);
  const serialized = JSON.stringify(validated.data);
  if (Buffer.byteLength(serialized, "utf8") > MAX_ELICITATION_STATE_BYTES) {
    throw new Error("MCP elicitation state exceeds the 256 KiB limit");
  }
  await rm(filePath, { force: true });
  await writeFile(filePath, serialized, {
    encoding: "utf8",
    mode: 0o600,
    flag: "wx",
  });
  await chmod(filePath, 0o600);
}

export async function loadPendingMcpElicitation(
  requestId: string,
): Promise<StoredMcpElicitationRecord> {
  const filePath = elicitationRecordPath(requestId);
  await assertSafeOwnedDir(resolveStoreDir()).catch(() => {
    throw new Error(
      `Pending MCP elicitation "${requestId}" was not found. Start a fresh tool call if the previous prompt expired.`,
    );
  });
  let size: number;
  try {
    const fileStats = await lstat(filePath);
    if (fileStats.isSymbolicLink() || !fileStats.isFile()) {
      throw new Error("Invalid state file");
    }
    const uid = process.getuid?.();
    if (uid !== undefined && fileStats.uid !== uid) {
      throw new Error("State file owner mismatch");
    }
    size = fileStats.size;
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
    await assertSafeOwnedDir(resolveStoreDir());
    await rm(elicitationRecordPath(requestId), { force: true });
  } catch {
    // Cleanup is best-effort after tool execution completes.
  }
}
