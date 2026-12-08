import { createHash } from "node:crypto";
import { readFile } from "node:fs/promises";
import { desktopShellResultSchema } from "@okouai/api-contracts/contracts/desktop-shell";
import { createDesktopShellCommand } from "../../lib/api/domains/computer-use";
import { waitForComputerUseCommand } from "../computer-use/wait-for-command";

// Desktop Shell accepts commands up to 64,000 characters.
const MAX_SHELL_COMMAND_LENGTH = 64_000;
// Printed only when every launch step succeeded; computed by the shell so the
// echoed command text cannot match it.
const STARTED_MARKER = "okou-pipe-host-ready-42";
const STARTED_ECHO = 'echo "okou-pipe-host-ready-$((40 + 2))"';

// Starts the host in its own session (setsid via `detached`): closing the
// Desktop Shell session kills its process group, including `nohup … &` jobs.
const DETACHED_LAUNCHER = [
  'if(typeof WebSocket!=="function"){console.error("okou pipe: Node.js 22 or newer is required on this computer");process.exit(3)}',
  'const log=require("node:fs").openSync(process.argv[3],"a")',
  'require("node:child_process").spawn(process.execPath,[process.argv[1],process.argv[2]],{detached:true,stdio:["ignore",log,log]}).unref()',
].join(";");

/**
 * Builds the Desktop Shell command that starts the pipe host detached, so the
 * pipe outlives the Shell session. Prefers a local `okou-gateway` binary
 * (`OKOU_GATEWAY_BIN` or on `PATH`, no Node.js required) and falls back to the
 * self-contained Node.js 22+ `pipe-host.js` script on machines running only
 * the macOS GUI Desktop app.
 */
export function buildHostLaunchCommand(
  hostScript: string,
  pipeUrl: string,
): string {
  if (!/^wss?:\/\/[A-Za-z0-9.:/_?=&%-]+$/.test(pipeUrl)) {
    throw new Error("Unexpected pipe URL");
  }
  const digest = createHash("sha256")
    .update(hostScript)
    .digest("hex")
    .slice(0, 16);
  const directory = '"$HOME/.okou/pipe"';
  const logFile = '"$HOME/.okou/pipe/host.log"';
  const script = `"$HOME/.okou/pipe/host-${digest}.mjs"`;
  const temp = `"$HOME/.okou/pipe/host-${digest}.mjs.$$"`;
  const launch = [
    `if [ -n "\${OKOU_GATEWAY_BIN:-}" ] && [ -x "$OKOU_GATEWAY_BIN" ]; then`,
    `"$OKOU_GATEWAY_BIN" pipe-host --daemonize --log ${logFile} '${pipeUrl}';`,
    `elif command -v okou-gateway >/dev/null 2>&1; then`,
    `okou-gateway pipe-host --daemonize --log ${logFile} '${pipeUrl}';`,
    `else`,
    `printf %s '${Buffer.from(hostScript).toString("base64")}' | base64 --decode > ${temp} && mv -f ${temp} ${script} && node -e '${DETACHED_LAUNCHER}' ${script} '${pipeUrl}' ${logFile};`,
    `fi`,
  ].join(" ");
  const command = [`mkdir -p ${directory}`, launch, STARTED_ECHO]
    .join(" && ")
    .concat("; exit");
  if (command.length > MAX_SHELL_COMMAND_LENGTH) {
    throw new Error(
      `The pipe host launch command is ${command.length} characters; Desktop Shell accepts ${MAX_SHELL_COMMAND_LENGTH}`,
    );
  }
  return command;
}

async function readHostScript(): Promise<string> {
  try {
    return await readFile(new URL("./pipe-host.js", import.meta.url), "utf8");
  } catch {
    throw new Error(
      "This Okou CLI build does not include the pipe host script (pipe-host.js)",
    );
  }
}

function decodeOutput(outputBase64: string | undefined): string {
  return outputBase64 === undefined
    ? ""
    : Buffer.from(outputBase64, "base64").toString("utf8");
}

/** Starts the pipe host on a Desktop computer through Desktop Shell. */
export async function wakeDesktopHost(
  connectionId: string | undefined,
  pipeUrl: string,
  hostScript?: string,
): Promise<void> {
  const command = buildHostLaunchCommand(
    hostScript ?? (await readHostScript()),
    pipeUrl,
  );
  const created = await createDesktopShellCommand({
    kind: "shell.cmd",
    hostId: connectionId,
    command,
    newSession: true,
    waitMs: 10_000,
    realtime: true,
  });
  let output = "";
  // Report nothing on stdout; the command's output is its own.
  await waitForComputerUseCommand(
    created,
    40,
    async (operation) => {
      const result = desktopShellResultSchema.parse(operation.result);
      output = decodeOutput(result.outputBase64);
      return "";
    },
    { progress: false },
  );
  if (!output.includes(STARTED_MARKER)) {
    throw new Error(
      `Could not start the pipe host on the computer.\n${output.trim()}`,
    );
  }
}
