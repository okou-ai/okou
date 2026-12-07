import {
  chmod,
  lstat,
  mkdir,
  readFile,
  unlink,
  writeFile,
} from "node:fs/promises";
import { homedir } from "node:os";
import { join } from "node:path";

import { connectorAccountTargetSchema } from "@okouai/api-contracts/contracts/connector-accounts";
import {
  MCP_ELICITATION_MAX_MESSAGE_LENGTH,
  MCP_ELICITATION_MAX_TITLE_LENGTH,
  mcpElicitationRequestedSchema,
} from "@okouai/api-contracts/validators/mcp-elicitation";
import {
  json,
  literal,
  object,
  record,
  string,
  uuid,
  enum as zEnum,
  type infer as zInfer,
} from "zod";

const MAX_ELICITATION_STATE_BYTES = 256 * 1024;
const MAX_REQUEST_STATE_LENGTH = 64 * 1024;
const ELICITATION_ID_SCHEMA = uuid();
const RESERVED_REQUEST_KEYS = new Set([
  "__proto__",
  "constructor",
  "prototype",
]);

export const elicitationRequestKeySchema = string()
  .max(128)
  .refine((key) => {
    return key.trim().length > 0 && !RESERVED_REQUEST_KEYS.has(key);
  });
export const elicitationRequestStateSchema = string().max(
  MAX_REQUEST_STATE_LENGTH,
);

const storedMcpElicitationSchema = object({
  version: literal(1),
  requestId: uuid(),
  threadId: uuid(),
  connectionId: uuid(),
  endpoint: string().min(1),
  connectorTarget: connectorAccountTargetSchema,
  toolName: string().min(1).max(256),
  arguments: record(string(), json()),
  protocolEra: zEnum(["modern", "legacy"]),
  requestKey: elicitationRequestKeySchema,
  requestState: elicitationRequestStateSchema.optional(),
  title: string().min(1).max(MCP_ELICITATION_MAX_TITLE_LENGTH).optional(),
  message: string().trim().min(1).max(MCP_ELICITATION_MAX_MESSAGE_LENGTH),
  requestedSchema: mcpElicitationRequestedSchema,
}).strict();

type StoredMcpElicitationRecord = zInfer<typeof storedMcpElicitationSchema>;

function resolveStoreDir(): string {
  const cacheHome =
    process.env.XDG_CACHE_HOME?.trim() || join(homedir(), ".cache");
  return join(cacheHome, "okou", "mcp-elicitations");
}

async function assertSafeOwnedDir(dir: string): Promise<void> {
  const stats = await lstat(dir);
  if (!stats.isDirectory()) {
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
  await writeFile(filePath, serialized, {
    encoding: "utf8",
    mode: 0o600,
    flag: "wx",
  });
}

export async function loadPendingMcpElicitation(
  requestId: string,
): Promise<StoredMcpElicitationRecord> {
  const filePath = elicitationRecordPath(requestId);
  let size: number;
  try {
    await assertSafeOwnedDir(resolveStoreDir());
    const fileStats = await lstat(filePath);
    if (!fileStats.isFile()) {
      throw new Error("Invalid state file");
    }
    const uid = process.getuid?.();
    if (uid !== undefined && fileStats.uid !== uid) {
      throw new Error("State file owner mismatch");
    }
    size = fileStats.size;
  } catch {
    throw new Error(
      `MCP elicitation "${requestId}" is unavailable. Check the previous tool outcome before starting a new call.`,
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
  if (
    !parsed.success ||
    parsed.data.requestId !== requestId.trim().toLowerCase()
  ) {
    throw new Error("Stored MCP elicitation state has an invalid schema");
  }
  return parsed.data;
}

export async function consumePendingMcpElicitation(
  requestId: string,
): Promise<void> {
  await assertSafeOwnedDir(resolveStoreDir());
  // Only one process can remove this record. A transport failure after dispatch
  // leaves the provider outcome uncertain, so the answer must stay consumed.
  await unlink(elicitationRecordPath(requestId));
}
