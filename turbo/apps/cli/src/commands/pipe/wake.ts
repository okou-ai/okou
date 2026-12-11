import { createHash } from "node:crypto";
import { readFile } from "node:fs/promises";
import {
  desktopShellResultSchema,
  type DesktopShellPipeGrant,
  type DesktopShellPipeMode,
} from "@okouai/api-contracts/contracts/desktop-shell";
import {
  createDesktopShellCommand,
  wakeDesktopPipeDirect,
} from "../../lib/api/domains/computer-use";
import {
  buildSignedPipeUrl,
  connectDirectPipe,
  connectPipe,
  isAllowedPipeRelayUrl,
  resolveGrantRelayUrl,
} from "../../lib/pipe/client";
import type { PipeConnection } from "../../lib/pipe/connection";
import type { PipeHostMode } from "../../lib/pipe/host";
import { waitForComputerUseCommand } from "../computer-use/wait-for-command";

// Desktop Shell accepts commands up to 64,000 characters.
const MAX_SHELL_COMMAND_LENGTH = 64_000;
// Printed only when every launch step succeeded; computed by the shell so the
// echoed command text cannot match it.
const STARTED_MARKER = "okou-pipe-host-ready-42";
const STARTED_ECHO = 'echo "okou-pipe-host-ready-$((40 + 2))"';

// Starts the host in its own session (setsid via `detached`): closing the
// Desktop Shell session kills its process group, including `nohup … &` jobs.
// Passes the signed pipe URL via an unlinked 0600 stdin file descriptor so it
// never appears in process argv (`ps` / `/proc/<pid>/cmdline`).
const DETACHED_LAUNCHER = [
  'if(typeof WebSocket!=="function"){console.error("okou pipe: Node.js 22 or newer is required on this computer");process.exit(3)}',
  'const fs=require("node:fs"),p=require("node:path"),c=require("node:crypto")',
  'const url=fs.readFileSync(0,"utf8").trim()',
  'const tmp=p.join(p.dirname(process.argv[2]),".url-"+c.randomBytes(12).toString("hex"))',
  'const w=fs.openSync(tmp,"wx",0o600);fs.writeSync(w,url+"\\n");fs.closeSync(w)',
  'const r=fs.openSync(tmp,"r");fs.unlinkSync(tmp)',
  'const log=fs.openSync(process.argv[2],"a",0o600)',
  'require("node:child_process").spawn(process.execPath,[process.argv[1],...process.argv.slice(3)],{detached:true,stdio:[r,log,log]}).unref()',
  "fs.closeSync(r);fs.closeSync(log)",
].join(";");

/**
 * Builds the Desktop Shell command that starts the pipe host detached, so the
 * pipe outlives the Shell session. Prefers a local `okou-gateway` binary
 * (`OKOU_GATEWAY_BIN` or on `PATH`, no Node.js required) and falls back to the
 * self-contained Node.js 22+ `pipe-host.js` script on machines running only
 * the macOS GUI Desktop app.
 *
 * The signed host URL is piped over stdin via shell-builtin `printf` so it is
 * never exposed in process argument lists.
 */
export function buildHostLaunchCommand(
  hostScript: string,
  pipeUrl: string,
  mode: PipeHostMode = "forward",
): string {
  if (
    !/^wss?:\/\/[A-Za-z0-9.:/_?=&%-]+$/.test(pipeUrl) ||
    !isAllowedPipeRelayUrl(pipeUrl)
  ) {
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
  const gatewayModeArgs = mode === "remote" ? " --mode remote" : "";
  const nodeModeArgs = mode === "remote" ? " --mode remote" : "";
  const gatewayCheck =
    mode === "remote"
      ? ` && "$GW" pipe-host --help 2>&1 | grep -q -- '--mode'`
      : "";
  const launch =
    mode === "remote"
      ? [
          `GW="";`,
          `if [ -n "\${OKOU_GATEWAY_BIN:-}" ] && [ -x "$OKOU_GATEWAY_BIN" ]; then GW="$OKOU_GATEWAY_BIN";`,
          `elif command -v okou-gateway >/dev/null 2>&1; then GW="$(command -v okou-gateway)"; fi;`,
          `if [ -n "$GW" ]${gatewayCheck}; then`,
          `printf '%s\\n' '${pipeUrl}' | "$GW" pipe-host${gatewayModeArgs} --daemonize --log ${logFile};`,
          `else`,
          `printf %s '${Buffer.from(hostScript).toString("base64")}' | base64 --decode > ${temp} && chmod 600 ${temp} && mv -f ${temp} ${script} && printf '%s\\n' '${pipeUrl}' | node -e '${DETACHED_LAUNCHER}' ${script} ${logFile}${nodeModeArgs};`,
          `fi`,
        ].join(" ")
      : [
          `if [ -n "\${OKOU_GATEWAY_BIN:-}" ] && [ -x "$OKOU_GATEWAY_BIN" ]; then`,
          `printf '%s\\n' '${pipeUrl}' | "$OKOU_GATEWAY_BIN" pipe-host --daemonize --log ${logFile};`,
          `elif command -v okou-gateway >/dev/null 2>&1; then`,
          `printf '%s\\n' '${pipeUrl}' | okou-gateway pipe-host --daemonize --log ${logFile};`,
          `else`,
          `printf %s '${Buffer.from(hostScript).toString("base64")}' | base64 --decode > ${temp} && chmod 600 ${temp} && mv -f ${temp} ${script} && printf '%s\\n' '${pipeUrl}' | node -e '${DETACHED_LAUNCHER}' ${script} ${logFile};`,
          `fi`,
        ].join(" ");
  const command = [
    `mkdir -p ${directory} && chmod 700 ${directory}`,
    launch,
    STARTED_ECHO,
  ]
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
  mode: PipeHostMode = "forward",
): Promise<void> {
  const command = buildHostLaunchCommand(
    hostScript ?? (await readHostScript()),
    pipeUrl,
    mode,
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

/**
 * Connects a CLI pipe from an API-issued grant.
 *
 * Uses stateless Ably direct wake (`wakeMode === "direct"`) when supported by
 * the host and API, and falls back to legacy `shell.cmd` launch for older hosts
 * during Release 1 rollout (removed in Release 2).
 */
export async function connectGrantPipe(options: {
  readonly connectionId?: string;
  readonly grant: DesktopShellPipeGrant;
  readonly mode: DesktopShellPipeMode;
  readonly hostScript?: string;
  readonly log?: (message: string) => void;
}): Promise<PipeConnection> {
  const relayUrl = resolveGrantRelayUrl(options.grant);
  const clientUrl = buildSignedPipeUrl(options.grant, "client", relayUrl);

  if (options.grant.wakeMode === "direct") {
    return connectDirectPipe(
      clientUrl,
      () => {
        return wakeDesktopPipeDirect({
          ...(options.connectionId ? { hostId: options.connectionId } : {}),
          pipeId: options.grant.pipeId,
          port: options.grant.port,
          exp: options.grant.exp,
          clientSig: options.grant.clientSig,
          mode: options.mode,
        });
      },
      { log: options.log },
    );
  }

  // Release 1 rollout fallback (CLI -> Desktop/Gateway/API): hosts without
  // `pipe.direct` or APIs predating `wakeMode: "direct"` use legacy `shell.cmd`.
  // Remove in Release 2 once minimumSupportedVersion guarantees `pipe.direct`.
  const hostUrl = buildSignedPipeUrl(options.grant, "host", relayUrl);
  return connectPipe(
    clientUrl,
    () => {
      return wakeDesktopHost(
        options.connectionId,
        hostUrl,
        options.hostScript,
        options.mode,
      );
    },
    { log: options.log },
  );
}
