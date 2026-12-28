import { createHash } from "node:crypto";
import { createReadStream } from "node:fs";
import { writeFile } from "node:fs/promises";
import { isDeepStrictEqual } from "node:util";

import type { CallToolResult, JSONObject } from "@modelcontextprotocol/client";
import {
  MCP_UPLOAD_MAX_BYTES,
  type McpConnector,
} from "@okouai/api-contracts/contracts/mcp-connectors";
import { base64, object, string } from "zod";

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
  readonly bytes: Buffer;
};

export async function readUpload(
  path: string | undefined,
  signal: AbortSignal,
): Promise<McpUpload | undefined> {
  if (path === undefined) return undefined;
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of createReadStream(path, { signal })) {
    const data = Buffer.from(chunk);
    size += data.length;
    if (size > MCP_UPLOAD_MAX_BYTES)
      throw new Error("MCP uploads are limited to 4 MiB");
    chunks.push(data);
  }
  signal.throwIfAborted();
  if (!size) throw new Error("Choose a non-empty file for MCP upload");
  const bytes = Buffer.concat(chunks, size);
  return { bytes, reference: describeBytes(bytes) };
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

export function materializeUpload(
  input: JSONObject,
  upload: McpUpload | undefined,
): JSONObject {
  if (!upload) return input;
  if (!isDeepStrictEqual(input.base64Content, upload.reference)) {
    throw new Error(
      "Resume with --upload-file pointing to the original, unchanged file",
    );
  }
  return { ...input, base64Content: upload.bytes.toString("base64") };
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
