import { readDeviceTarget } from "@okouai/api-contracts/validators/device-id";
import { open, writeFile } from "node:fs/promises";
import { basename } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import {
  enum as enumSchema,
  type infer as Infer,
  number,
  object,
  record,
  strictObject,
  string,
  unknown,
  uuid,
} from "zod";
import { chromeChannel } from "@okouai/core/node-tunnel/chrome";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import { openCliTunnel } from "../../lib/remote/tunnel";

const MAX_FILE = 32 * 1024 * 1024;
const UPLOAD_CHUNK = 36 * 1024;
const savedDownload = object({
  ref: uuid(),
  path: string().startsWith("/").max(4096),
  size: number().int().min(0).max(MAX_FILE),
});
type SavedDownload = Infer<typeof savedDownload>;
const reply = object({
  error: string().optional(),
  next: enumSchema(["write", "read", "download", "wait"]).optional(),
  download: savedDownload.optional(),
  offset: number().int().min(0).max(MAX_FILE).optional(),
  chunk: string()
    .max(768 * 1024)
    .optional(),
  result: record(string(), unknown()).optional(),
});

const payload = strictObject({
  deviceId: uuid(),
  profileId: uuid(),
  args: record(string(), unknown()).default({}),
  file: string().min(1).optional(),
  out: string().min(1).optional(),
});

async function uploadBlock(
  file: Awaited<ReturnType<typeof open>> | undefined,
  sent: number,
  offset: number | undefined,
) {
  if (!file || offset !== sent) throw new Error("Unexpected upload request.");
  const { buffer, bytesRead } = await file.read(Buffer.alloc(UPLOAD_CHUNK));
  if (!bytesRead || sent + bytesRead > MAX_FILE)
    throw new Error("Upload file changed during transfer.");
  return buffer.subarray(0, bytesRead);
}

async function receive(
  exchange: (message: unknown) => Promise<unknown>,
  message: unknown,
) {
  try {
    return reply.parse(await exchange(message));
  } catch {
    throw new Error(
      "Chrome action interrupted. The outcome is unknown. Inspect the target before continuing.",
    );
  }
}

// The Chrome channel can only identify a download. Read the saved bytes
// through the same computer's independently checked Control file service.
async function readDownload(
  deviceId: string,
  endpointId: string,
  download: SavedDownload,
  signal: AbortSignal,
) {
  const tunnel = await openCliTunnel({
    deviceId,
    service: "control",
    services: ["svc:fs"],
  });
  try {
    signal.throwIfAborted();
    if (tunnel.session.welcome.endpointId !== endpointId)
      throw new Error("Computer changed during download.");
    const response = await nodeTunnelFetch(tunnel.session, "svc:fs", {
      ...tunnel.thread,
      method: "GET",
      path: "/v1/fs/read?path=" + encodeURIComponent(download.path),
      reason: "Deliver the selected Chrome download",
      signal,
    });
    if (response.status !== 200)
      throw new Error("Chrome download unavailable on this computer.");
    const bytes = Buffer.alloc(download.size);
    let offset = 0;
    await response.body.pipeTo(
      new WritableStream<Uint8Array>({
        write(value) {
          if (offset + value.length > bytes.length)
            throw new Error("Chrome download changed during transfer.");
          bytes.set(value, offset);
          offset += value.length;
        },
      }),
      { signal },
    );
    if (offset !== bytes.length) throw new Error("Incomplete Chrome download.");
    return bytes;
  } finally {
    tunnel.close("Chrome download finished");
  }
}

async function finish(
  response: Infer<typeof reply>,
  out: string | undefined,
  buffers: Buffer[],
) {
  if (response.error) throw new Error(response.error);
  if (!response.result || response.next)
    throw new Error("Incomplete Chrome response.");
  if (out) {
    const bytes = Buffer.concat(buffers);
    if (!buffers.length || response.result.size !== bytes.length)
      throw new Error("Incomplete Chrome file.");
    await writeFile(out, bytes, { flag: "wx", mode: 0o600 });
  }
  return { ...response.result, ...(out ? { path: out } : {}) };
}

async function transfer(
  exchange: (message: unknown) => Promise<unknown>,
  request: unknown,
  file: Awaited<ReturnType<typeof open>> | undefined,
  out: string | undefined,
  readSaved: ((download: SavedDownload) => Promise<Buffer>) | undefined,
) {
  const buffers: Buffer[] = [];
  let received = 0;
  let sent = 0;
  let message = request;
  for (;;) {
    const response = await receive(exchange, message);
    if (response.error) throw new Error(response.error);
    if (response.next === "download") {
      if (
        !readSaved ||
        !response.download ||
        buffers.length ||
        response.chunk !== undefined
      )
        throw new Error("Unexpected Chrome download.");
      const bytes = await readSaved(response.download);
      const final = await receive(exchange, { offset: bytes.length });
      return finish(final, out, [bytes]);
    }
    if (response.chunk !== undefined) {
      if (!out || received !== response.offset)
        throw new Error("Unexpected file block. Check the out path.");
      const block = Buffer.from(response.chunk, "base64");
      received += block.length;
      if (block.toString("base64") !== response.chunk || received > MAX_FILE)
        throw new Error("Invalid or oversized Chrome file.");
      buffers.push(block);
    }
    if (!response.next) return finish(response, out, buffers);
    if (response.next === "write") {
      const block = await uploadBlock(file, sent, response.offset);
      message = { offset: sent, chunk: block.toString("base64") };
      sent += block.length;
    } else if (response.next === "read") {
      message = { offset: received };
    } else {
      await delay(350);
      message = {};
    }
  }
}

// The extension also speaks page commands. Keep discovery and direct
// dispatch restricted to profile operations.
function profileOperation(op: string) {
  return (
    /^(?:capabilities|task|history|bookmarks|windows|tabGroups|topSites|sessions|changes|content|assets|media|downloads|uploads|clipboard)\./u.test(
      op,
    ) ||
    /^tabs\.(?:get|create|mark|search|query|group|move|remove|release|ungroup|update)$/u.test(
      op,
    ) ||
    op === "notify"
  );
}

function profileCapabilities(result: Record<string, unknown>) {
  const operations = record(string(), string()).parse(result.operations);
  return {
    ...result,
    usage: [
      "For page reads, input, clicks and screenshots use okou browser use and agent-browser --session <returned session>.",
      "Use tab IDs from tabs.search and refs from history or bookmarks. Preview changes and check task.status for opened tabs.",
      "For uploads.choose and uploads.attach, hold the selected tab. Pass file to uploads.attach or out to content.export, downloads.deliver and assets.bundle at the top level of --payload.",
      "Use downloads.wait for up to 30000 ms, then check downloads.status with the same download ID.",
      "Use the selected profile's Computer Control grant and site access. Never replay uncertain changes.",
    ],
    operations: Object.fromEntries(
      Object.entries(operations).filter(([name]) => {
        return profileOperation(name);
      }),
    ),
  };
}

function parseRequest(op: string, request: unknown) {
  if (!profileOperation(op))
    throw new Error(
      "Use okou browser use to bind the tab and agent-browser --session <session> for page operations. Use agent-browser plugin run okou capabilities.get for profile operations.",
    );
  const parsed = payload.safeParse(readDeviceTarget(request));
  if (!parsed.success)
    throw new Error(
      "Use --payload with an exact deviceId and profileId (UUIDs), optional args object, file or out. See agent-browser plugin run okou help.",
    );
  const { args, file, out } = parsed.data;
  if (
    op === "downloads.wait" &&
    typeof args.timeout === "number" &&
    args.timeout > 30_000
  )
    throw new Error(
      "Wait at most 30000 ms, then use downloads.status with the same download ID.",
    );
  if ((op === "uploads.attach") !== !!file)
    throw new Error(
      "Set file in --payload only and always for uploads.attach.",
    );
  const exportFile = [
    "content.export",
    "downloads.deliver",
    "assets.bundle",
  ].includes(op);
  if (exportFile !== !!out)
    throw new Error(
      "Set out in --payload for exports, bundles and downloads.deliver only.",
    );
  return parsed.data;
}

export async function performChromeAction(op: string, request: unknown) {
  const {
    deviceId,
    profileId,
    args,
    file: source,
    out,
  } = parseRequest(op, request);
  // Upstream ends the plugin process at 60s. Include tunnel setup in our
  // budget and stop before then so interrupted writes can be reported.
  const deadline = AbortSignal.timeout(50_000);
  const file = source ? await open(source, "r") : undefined;
  try {
    if (file && source) {
      const stat = await file.stat();
      if (!stat.isFile() || !stat.size || stat.size > MAX_FILE)
        throw new Error("Choose a non-empty file up to 32 MiB.");
      args.file = { name: basename(source), size: stat.size };
    }
    deadline.throwIfAborted();
    const tunnel = await openCliTunnel({
      deviceId,
      service: "control",
      services: ["svc:chrome"],
    });
    try {
      deadline.throwIfAborted();
      const stream = await tunnel.session.openStream("svc:chrome", {
        signal: deadline,
        ...tunnel.thread,
        reason: "Use a selected Chrome profile",
      });
      const channel = chromeChannel(stream);
      const abort = new AbortController();
      const cancelDownload = () => {
        abort.abort();
      };
      channel.closed.then(cancelDownload, cancelDownload);
      deadline.addEventListener("abort", channel.close, { once: true });
      try {
        deadline.throwIfAborted();
        const result = await transfer(
          channel.exchange,
          { kind: "action", profileId, op, args },
          file,
          out,
          op === "downloads.deliver" &&
            typeof args.download === "string" &&
            args.asset === undefined
            ? (download) => {
                if (download.ref !== args.download)
                  throw new Error("Chrome download reference changed.");
                return readDownload(
                  deviceId,
                  tunnel.session.welcome.endpointId,
                  download,
                  AbortSignal.any([deadline, abort.signal]),
                );
              }
            : undefined,
        );
        return {
          deviceId,
          profileId,
          op,
          result:
            op === "capabilities.get" ? profileCapabilities(result) : result,
        };
      } finally {
        deadline.removeEventListener("abort", channel.close);
        channel.close();
      }
    } finally {
      tunnel.close("Chrome action finished");
    }
  } catch (error) {
    if (deadline.aborted)
      throw new Error(
        "Chrome operation timed out. Inspect the target before continuing. Never replay an uncertain write.",
      );
    throw error;
  } finally {
    await file?.close();
  }
}
