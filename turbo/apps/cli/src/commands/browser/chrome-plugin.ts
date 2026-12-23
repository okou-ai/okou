import { Command } from "commander";
import { literal, record, strictObject, string, unknown } from "zod";
import { performChromeAction } from "./chrome-action";

const protocol = "agent-browser.plugin.v1";
const envelope = strictObject({
  protocol: literal(protocol),
  capability: literal("command.run"),
  type: string().min(1),
  request: record(string(), unknown()),
});

// agent-browser writes one JSON object and closes stdin. The Chrome request
// itself is limited to 64 KiB, with file contents on a separate stream.
async function readRequest() {
  if (process.stdin.isTTY)
    throw new Error("Use agent-browser plugin run okou help.");
  const chunks: Buffer[] = [];
  let size = 0;
  for await (const chunk of process.stdin as AsyncIterable<unknown>) {
    if (!Buffer.isBuffer(chunk) || size + chunk.length > 128 * 1024)
      throw new Error("Invalid or oversized agent-browser request.");
    chunks.push(chunk);
    size += chunk.length;
  }
  let value: unknown;
  try {
    value = JSON.parse(Buffer.concat(chunks).toString("utf8"));
  } catch {
    throw new Error("Expected an agent-browser JSON request.");
  }
  const parsed = envelope.safeParse(value);
  if (!parsed.success)
    throw new Error("Expected an agent-browser.plugin.v1 command.run request.");
  return parsed.data;
}

async function runPlugin() {
  const { type, request } = await readRequest();
  if (type === "help") {
    return {
      usage: [
        "Use okou browser profiles to select the exact computer and profile with Computer Control.",
        'agent-browser plugin run okou capabilities.get --payload \'{"connectionId":"<device>","profileId":"<profile>"}\'',
        'agent-browser plugin run okou history.search --payload \'{"connectionId":"<device>","profileId":"<profile>","args":{"query":"Design","limit":5}}\'',
        "Keep the same IDs. Pass operation fields in args and local file or out paths alongside args. Preview edits and verify results. Never replay uncertain writes.",
        "For page operations bind a tab with okou browser use and use agent-browser --session <returned session>.",
      ],
    };
  }
  return performChromeAction(type, request);
}

// The upstream CLI discards stderr and nonzero exits. It surfaces errors
// and exits nonzero for a valid protocol response with success=false.
export const chromePluginCommand = new Command("__plugin").action(async () => {
  try {
    const result = await runPlugin();
    console.log(JSON.stringify({ protocol, success: true, ...result }));
  } catch (error) {
    console.log(
      JSON.stringify({
        protocol,
        success: false,
        error:
          error instanceof Error ? error.message : "Chrome operation failed.",
      }),
    );
  }
});
