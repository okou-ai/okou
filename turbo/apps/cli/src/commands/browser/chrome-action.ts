import { open, writeFile } from "node:fs/promises";
import { basename } from "node:path";
import { setTimeout as delay } from "node:timers/promises";
import { Command } from "commander";
import {
  enum as enumSchema,
  number,
  object,
  record,
  string,
  unknown,
  uuid,
} from "zod";
import { chromeChannel } from "@okouai/core/node-tunnel/chrome";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { openCliTunnel } from "../../lib/remote/tunnel";

const MAX_FILE = 32 * 1024 * 1024;
const UPLOAD_CHUNK = 36 * 1024;
const reply = object({
  error: string().optional(),
  next: enumSchema(["approve", "write", "read", "wait"]).optional(),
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

async function transfer(
  exchange: (message: unknown) => Promise<unknown>,
  request: unknown,
  file: Awaited<ReturnType<typeof open>> | undefined,
  out: string | undefined,
) {
  const buffers: Buffer[] = [];
  let received = 0;
  let sent = 0;
  let prompted = false;
  let message = request;
  for (;;) {
    const response = await receive(exchange, message);
    if (response.error) throw new Error(response.error);
    if (response.chunk !== undefined) {
      if (!out || received !== response.offset)
        throw new Error("Unexpected file block. Check --out.");
      const block = Buffer.from(response.chunk, "base64");
      received += block.length;
      if (block.toString("base64") !== response.chunk || received > MAX_FILE)
        throw new Error("Invalid or oversized Chrome file.");
      buffers.push(block);
    }
    if (!response.next) {
      if (!response.result) throw new Error("Incomplete Chrome response.");
      if (out) {
        if (!buffers.length || response.result.size !== received)
          throw new Error("Incomplete Chrome file.");
        await writeFile(out, Buffer.concat(buffers), {
          flag: "wx",
          mode: 0o600,
        });
      }
      return { ...response.result, ...(out ? { path: out } : {}) };
    }
    if (response.next === "write") {
      const block = await uploadBlock(file, sent, response.offset);
      message = { offset: sent, chunk: block.toString("base64") };
      sent += block.length;
    } else if (response.next === "read") {
      message = { offset: received };
    } else {
      if (response.next === "approve" && !prompted) {
        prompted = true;
        console.error(
          "Review this request in the Okou extension on the selected Mac.",
        );
      }
      await delay(response.next === "approve" ? 800 : 350);
      message = {};
    }
  }
}

async function performAction(op: string, options: Options) {
  const connectionId = uuid().parse(options.connectionId);
  const profileId = uuid().parse(options.profileId);
  const args = record(string(), unknown()).parse(
    JSON.parse(options.args ?? "{}"),
  );
  if ((op === "uploads.attach") !== !!options.file)
    throw new Error("Use --file only and always with uploads.attach.");
  const exportFile = [
    "page.screenshot",
    "element.screenshot",
    "content.export",
    "downloads.deliver",
    "assets.bundle",
  ].includes(op);
  if (exportFile !== !!options.out)
    throw new Error(
      "Use --out only for screenshots, exports, bundles and downloads.deliver.",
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
      const deadline = setTimeout(() => {
        return channel.close();
      }, 180_000);
      try {
        const result = await transfer(
          channel.exchange,
          { kind: "action", profileId, op, args },
          file,
          options.out,
        );
        console.log(JSON.stringify({ connectionId, profileId, op, result }));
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
    "Perform one scoped operation in a Chrome profile. Returns JSON.",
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
  okou browser action tabs.readMany --args '{"tabs":["<handle>","<handle>"]}'
  okou browser action page.screenshot --args '{"tab":"<handle>"}' --out page.png

Use current handles only. Confirm the selected account and any changes. For
approval, ask the user to open the extension on their Mac. If disconnected,
check the outcome before proceeding. Never repeat uncertain writes.`,
  )
  .action(withErrorHandler(performAction));
