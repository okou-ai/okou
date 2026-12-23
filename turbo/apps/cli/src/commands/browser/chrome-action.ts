import { open, writeFile } from "node:fs/promises";
import { basename } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { Command } from "commander";
import {
  enum as enumSchema,
  type infer as Infer,
  number,
  object,
  record,
  string,
  unknown,
  uuid,
} from "zod";
import { chromeChannel } from "@okouai/core/node-tunnel/chrome";
import { nodeTunnelFetch } from "@okouai/core/node-tunnel/http";
import { withErrorHandler } from "../../lib/command/with-error-handler";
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
  next: enumSchema(["approve", "write", "read", "download", "wait"]).optional(),
  download: savedDownload.optional(),
  offset: number().int().min(0).max(MAX_FILE).optional(),
  chunk: string()
    .max(768 * 1024)
    .optional(),
  result: record(string(), unknown()).optional(),
});

interface Options {
  connectionId: string;
  profileId: string;
  args?: string;
  file?: string;
  out?: string;
}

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
  connectionId: string,
  endpointId: string,
  download: SavedDownload,
  signal: AbortSignal,
) {
  const tunnel = await openCliTunnel({
    connectionId,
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
  let legacyNotice = false;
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
        throw new Error("Unexpected file block. Check --out.");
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
      // Already-installed protocol 2 extensions can still request a decision.
      if (response.next === "approve" && !legacyNotice) {
        legacyNotice = true;
        console.error(
          "An older Okou extension is waiting in Chrome. Update Desktop and reload the extension to use Computer Control directly.",
        );
      }
      await delay(response.next === "approve" ? 800 : 350);
      message = {};
    }
  }
}

// Older extensions still advertise the full protocol 2 catalog. Filter
// discovery and dispatch together, including operations invoked by name.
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
    // Legacy help also suggests duplicate page actions that this CLI rejects.
    usage: [
      "For page reads, input, clicks and screenshots use okou browser use and agent-browser --session <returned session>.",
      "Use tab IDs from tabs.search and refs from history or bookmarks. Preview changes and check task.status for opened tabs.",
      "Hold the selected tab for uploads.choose and uploads.attach --file. Use --out for content.export, downloads.deliver and assets.bundle.",
      "Use the selected profile's Computer Control grant and site access. Never replay uncertain changes.",
    ],
    operations: Object.fromEntries(
      Object.entries(operations).filter(([name]) => {
        return profileOperation(name);
      }),
    ),
  };
}

async function performAction(op: string, options: Options) {
  if (!profileOperation(op))
    throw new Error(
      "Use okou browser use to bind the tab and agent-browser --session <session> for page operations. Use action capabilities.get for profile operations.",
    );
  const connectionId = uuid().parse(options.connectionId);
  const profileId = uuid().parse(options.profileId);
  const args = record(string(), unknown()).parse(
    JSON.parse(options.args ?? "{}"),
  );
  if ((op === "uploads.attach") !== !!options.file)
    throw new Error("Use --file only and always with uploads.attach.");
  const exportFile = [
    "content.export",
    "downloads.deliver",
    "assets.bundle",
  ].includes(op);
  if (exportFile !== !!options.out)
    throw new Error(
      "Use --out only for exports, bundles and downloads.deliver.",
    );
  const file = options.file ? await open(options.file, "r") : undefined;
  try {
    if (file && options.file) {
      const stat = await file.stat();
      if (!stat.isFile() || !stat.size || stat.size > MAX_FILE)
        throw new Error("Choose a non-empty file up to 32 MiB.");
      args.file = { name: basename(options.file), size: stat.size };
    }
    const tunnel = await openCliTunnel({
      connectionId,
      service: "control",
      services: ["svc:chrome"],
    });
    try {
      const stream = await tunnel.session.openStream("svc:chrome", {
        ...tunnel.thread,
        reason: "Use a selected Chrome profile",
      });
      const channel = chromeChannel(stream);
      const abort = new AbortController();
      const cancelDownload = () => {
        abort.abort();
      };
      channel.closed.then(cancelDownload, cancelDownload);
      const deadline = setTimeout(() => {
        abort.abort();
        channel.close();
      }, 180_000);
      try {
        const result = await transfer(
          channel.exchange,
          { kind: "action", profileId, op, args },
          file,
          options.out,
          op === "downloads.deliver" &&
            typeof args.download === "string" &&
            args.asset === undefined
            ? (download) => {
                if (download.ref !== args.download)
                  throw new Error("Chrome download reference changed.");
                return readDownload(
                  connectionId,
                  tunnel.session.welcome.endpointId,
                  download,
                  abort.signal,
                );
              }
            : undefined,
        );
        console.log(
          JSON.stringify({
            connectionId,
            profileId,
            op,
            result:
              op === "capabilities.get" ? profileCapabilities(result) : result,
          }),
        );
      } finally {
        clearTimeout(deadline);
        channel.close();
      }
    } finally {
      tunnel.close("Chrome action finished");
    }
  } finally {
    await file?.close();
  }
}

export const chromeActionCommand = new Command("action")
  .description(
    "Manage a Chrome profile, tabs, history, bookmarks or file transfers. Returns JSON.",
  )
  .argument(
    "<operation>",
    "Start with capabilities.get for available operations and arguments",
  )
  .requiredOption("--connection-id <id>", "Exact Computer ID")
  .requiredOption("--profile-id <id>", "Profile ID from browser profiles")
  .option("--args <json>", "Operation fields as a JSON object")
  .option("--file <path>", "Local upload source for uploads.attach")
  .option("--out <path>", "New local output file, never overwrite")
  .addHelpText(
    "after",
    `
Examples (include --connection-id and --profile-id on every call):
  okou browser action capabilities.get
  okou browser action tabs.search --args '{"query":"Design"}'
  okou browser action history.search --args '{"query":"Design","limit":5}'
  okou browser action content.export --args '{"tab":"<handle>","format":"pdf"}' --out page.pdf

For page reads, input, clicks and screenshots bind a tab with okou browser use.
Use agent-browser --session <returned session> for all page operations.

Chrome actions use the selected Mac's Desktop Computer Control grant.
Use current handles only. Check the account, preview changes and verify the
outcome. Never repeat uncertain writes after a disconnect.`,
  )
  .action(withErrorHandler(performAction));
