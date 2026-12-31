import {
  CONNECTOR_PROXY_FORWARD_PREFIX,
  isConnectorProxyForwardHeader,
} from "@okouai/api-contracts/contracts/client-headers";
import { badRequestMessage, httpError } from "../../lib/error";
import { safeJsonParse, settle } from "../utils";

// The Worker needs room for both the original bytes and the parsed fields.
// Opaque uploads stream directly unless signing requires a payload hash.
const MAX_BUFFERED_BYTES = 16 * 1024 * 1024;

export function providerRequestHeaders(source: Headers): Headers | null {
  const headers = new Headers();
  const contentType = source.get("content-type");
  if (contentType !== null) {
    headers.set("content-type", contentType);
  }
  for (const [key, value] of source) {
    if (!key.startsWith(CONNECTOR_PROXY_FORWARD_PREFIX)) {
      continue;
    }
    if (
      !isConnectorProxyForwardHeader(key) ||
      value.length > 4096 ||
      !/^[\x20-\x7e]*$/u.test(value)
    ) {
      return null;
    }
    headers.set(key.slice(CONNECTOR_PROXY_FORWARD_PREFIX.length), value);
  }
  return headers;
}

function tooLarge() {
  return httpError(
    413,
    "PAYLOAD_TOO_LARGE",
    "Inspected or signed request body exceeds 16 MiB",
  );
}

export async function bufferConnectorBody(
  request: Request,
  signal: AbortSignal,
) {
  if (Number(request.headers.get("content-length")) > MAX_BUFFERED_BYTES) {
    return tooLarge();
  }
  let size = 0;
  const limited = request.body?.pipeThrough(
    new TransformStream<Uint8Array, Uint8Array>({
      transform(chunk, controller) {
        size += chunk.byteLength;
        if (size > MAX_BUFFERED_BYTES) {
          controller.error(new Error("Request body too large"));
          return;
        }
        controller.enqueue(chunk);
      },
    }),
    { signal },
  );
  const result = await settle(new Response(limited).arrayBuffer(), signal);
  if (size > MAX_BUFFERED_BYTES) {
    return tooLarge();
  }
  return result.ok ? result.value : badRequestMessage("Invalid request body");
}

export interface ConnectorPayload {
  readonly body: ArrayBuffer | ReadableStream<Uint8Array> | null;
  readonly keys: readonly string[];
  readonly actions: readonly (string | File)[];
}

function mediaType(contentType: string) {
  return contentType.split(";", 1)[0]?.trim().toLowerCase();
}

// A fixed header must keep the inspected format. Multipart parameters include
// the boundary separating fields in the original bytes.
export function matchesConnectorContentType(
  original: string | null,
  configured: string,
): boolean {
  const type = mediaType(original ?? "");
  return type?.startsWith("multipart/")
    ? original === configured
    : type === mediaType(configured);
}

// Inspect structured names before resolving credentials, but send the original
// bytes. Re-encoding can change repeated fields, boundaries and signatures.
export async function readConnectorPayload(
  request: Request,
  signal: AbortSignal,
): Promise<
  | ConnectorPayload
  | ReturnType<typeof badRequestMessage>
  | ReturnType<typeof tooLarge>
> {
  const contentType = request.headers.get("content-type") ?? "";
  const type = mediaType(contentType);
  const form =
    type === "application/x-www-form-urlencoded" ||
    type === "multipart/form-data";
  const json =
    type === "application/json" ||
    type?.endsWith("+json") ||
    type?.startsWith("application/x-amz-json-");
  if (!request.body || (!form && !json)) {
    return { body: request.body, keys: [], actions: [] };
  }
  const body = await bufferConnectorBody(request, signal);
  if ("status" in body) {
    return body;
  }
  if (form) {
    const parsed = await settle(
      new Response(body, {
        headers: { "content-type": contentType },
      }).formData(),
      signal,
    );
    if (!parsed.ok) {
      return badRequestMessage("Invalid form body");
    }
    return {
      body,
      keys: [...parsed.value.keys()],
      actions: parsed.value.getAll("Action"),
    };
  }
  const parsed = safeJsonParse(new TextDecoder().decode(body));
  if (parsed === undefined) {
    return badRequestMessage("Invalid JSON body");
  }
  const keys =
    parsed && typeof parsed === "object" && !Array.isArray(parsed)
      ? Object.keys(parsed)
      : [];
  return { body, keys, actions: [] };
}
