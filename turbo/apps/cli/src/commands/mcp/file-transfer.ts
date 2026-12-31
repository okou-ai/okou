import { createHash, randomUUID } from "node:crypto";
import { openAsBlob } from "node:fs";
import { writeFile } from "node:fs/promises";
import { StringDecoder } from "node:string_decoder";
import { isDeepStrictEqual } from "node:util";

import type { CallToolResult, JSONObject } from "@modelcontextprotocol/client";
import {
  MCP_UPLOAD_MAX_BYTES,
  type McpConnector,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { base64, object, string } from "zod";

export const uploadSizeLimit = `${MCP_UPLOAD_MAX_BYTES / (1024 * 1024)} MiB`;

interface FileOptions {
  readonly uploadFile?: string;
  readonly outputFile?: string;
}

// Bind local files to an explicit, catalog-authenticated provider and operation.
// A tool with the same name on a custom server must never receive these bytes.
export function checkFileRoute(
  routes: McpConnector[],
  tool: string,
  options: FileOptions,
) {
  if (options.uploadFile === undefined && options.outputFile === undefined)
    return;
  const supported = routes.some((route) => {
    return (
      route.target.kind === "builtin" &&
      route.target.connectorSlug === "google-workspace-drive-mcp" &&
      route.slug === route.target.connectorSlug &&
      route.server === "drive" &&
      route.endpoint === "https://drivemcp.googleapis.com/mcp/v1" &&
      route.toolPermissions !== undefined
    );
  });
  if (
    !supported ||
    (options.uploadFile !== undefined &&
      tool !== "create_file" &&
      tool !== "upload_file_revision") ||
    (options.outputFile !== undefined && tool !== "download_file_content")
  ) {
    throw new Error(
      "File transfer requires the official Drive MCP upload or download tool",
    );
  }
}

function describeBytes(bytes: Buffer) {
  return {
    byteLength: bytes.length,
    sha256: createHash("sha256").update(bytes).digest("hex"),
  };
}

export type McpUpload = {
  readonly reference: ReturnType<typeof describeBytes>;
  readonly file: Blob;
  readonly marker: string;
};

export async function readUpload(
  path: string | undefined,
  signal: AbortSignal,
): Promise<McpUpload | undefined> {
  if (path === undefined) return undefined;
  // The file-backed Blob checks for modifications before each read. Hash it
  // for approval first, without retaining the bytes during discovery or consent.
  const file = await openAsBlob(path);
  if (!file.size) throw new Error("Choose a non-empty file for MCP upload");
  if (file.size > MCP_UPLOAD_MAX_BYTES)
    throw new Error(`MCP uploads are limited to ${uploadSizeLimit}`);
  const hash = createHash("sha256");
  for await (const chunk of file.stream()) {
    signal.throwIfAborted();
    hash.update(chunk);
  }
  signal.throwIfAborted();
  return {
    file,
    marker: randomUUID(),
    reference: { byteLength: file.size, sha256: hash.digest("hex") },
  };
}

export function attachUpload(
  input: JSONObject,
  tool: string,
  upload: McpUpload,
) {
  if (
    ["textContent", "base64Content", "content"].some((key) => {
      return Object.hasOwn(input, key);
    })
  )
    throw new Error("Do not mix --upload-file with inline file content");
  if (
    typeof input.contentMimeType !== "string" ||
    !input.contentMimeType.trim()
  ) {
    throw new Error("Specify contentMimeType in --input for the uploaded file");
  }
  return {
    ...(tool === "create_file" ? { disableConversionToGoogleType: true } : {}),
    ...input,
    base64Content: upload.reference,
  };
}

export function markUpload(
  input: JSONObject,
  upload: McpUpload | undefined,
): JSONObject {
  if (!upload) return input;
  if (!isDeepStrictEqual(input.base64Content, upload.reference)) {
    throw new Error(
      "Resume with --upload-file pointing to the original, unchanged file",
    );
  }
  return { ...input, base64Content: upload.marker };
}

async function* encodeUpload(
  upload: McpUpload,
  prefix: string,
  suffix: string,
  signal: AbortSignal,
) {
  // StringDecoder carries incomplete three-byte groups across file reads.
  const encoder = new StringDecoder("base64");
  const hash = createHash("sha256");
  yield Buffer.from(prefix);
  for await (const chunk of upload.file.stream()) {
    signal.throwIfAborted();
    hash.update(chunk);
    yield Buffer.from(encoder.write(chunk), "ascii");
  }
  // The firewall requires a complete body before forwarding the call.
  if (hash.digest("hex") !== upload.reference.sha256)
    throw new Error("The upload file changed after approval");
  yield Buffer.from(encoder.end() + suffix);
}

// The SDK serializes the small JSON-RPC envelope, including its own id and
// continuation fields. Only expand our unique marker on the actual POST.
export function streamUpload(
  body: RequestInit["body"],
  upload: McpUpload,
  headers: Headers,
  signal: AbortSignal,
) {
  if (typeof body !== "string") throw new Error("Expected a JSON MCP request");
  const [prefix, suffix, extra] = body.split(upload.marker);
  if (
    !prefix?.endsWith('"base64Content":"') ||
    !suffix?.startsWith('"') ||
    extra !== undefined
  )
    throw new Error("Invalid MCP file upload envelope");
  const encodedSize = 4 * Math.ceil(upload.reference.byteLength / 3);
  headers.set(
    "Content-Length",
    String(Buffer.byteLength(prefix) + encodedSize + Buffer.byteLength(suffix)),
  );
  return {
    body: ReadableStream.from(encodeUpload(upload, prefix, suffix, signal)),
    duplex: "half" as const,
  };
}

const downloadedFile = object({
  content: base64(),
  mimeType: string().optional(),
  id: string().optional(),
});

function filePayload(result: CallToolResult): unknown {
  if (result.structuredContent) return result.structuredContent;
  const [part] = result.content;
  if (result.content.length === 1 && part?.type === "text") {
    try {
      return JSON.parse(part.text);
    } catch {
      return undefined;
    }
  }
  return undefined;
}

export async function saveDownload(
  path: string | undefined,
  result: CallToolResult,
  signal: AbortSignal,
): Promise<CallToolResult> {
  if (path === undefined || result.isError) return result;
  const parsed = downloadedFile.safeParse(filePayload(result));
  if (!parsed.success) throw new Error("Drive returned invalid file content");
  const { content, id, mimeType } = parsed.data;
  const bytes = Buffer.from(content, "base64");
  if (bytes.toString("base64") !== content)
    throw new Error("Drive returned invalid file content");
  signal.throwIfAborted();
  // Never follow a provider-supplied path or replace an existing workspace file.
  await writeFile(path, bytes, { flag: "wx", mode: 0o600, signal });
  return {
    content: [],
    structuredContent: {
      path,
      ...describeBytes(bytes),
      ...(id ? { id } : {}),
      ...(mimeType ? { mimeType } : {}),
    },
  };
}
