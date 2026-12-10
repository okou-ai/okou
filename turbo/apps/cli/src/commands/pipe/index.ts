import { readFileSync } from "node:fs";
import type { Server } from "node:net";
import { Command, InvalidArgumentError } from "commander";
import { createDesktopShellPipeGrant } from "../../lib/api/domains/computer-use";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  buildSignedPipeUrl,
  connectPipe,
  serveForward,
} from "../../lib/pipe/client";
import { runPipeHost } from "../../lib/pipe/host";
import { addRemoteConnectionOption } from "../remote-connection-option";
import { wakeDesktopHost } from "./wake";

interface ConnectionOptions {
  readonly connectionId?: string;
}

interface PipeCommandOptions {
  readonly hostScript?: string;
}

function parsePort(value: string): number {
  const port = Number(value);
  if (!Number.isInteger(port) || port < 1 || port > 65_535) {
    throw new InvalidArgumentError("Expected a TCP port from 1 to 65535");
  }
  return port;
}

function log(message: string): void {
  console.error(`okou pipe: ${message}`);
}

export function createPipeCommand(
  commandOptions: PipeCommandOptions = {},
): Command {
  const forwardCommand = addRemoteConnectionOption(
    new Command("forward"),
    "Desktop",
  )
    .description(
      "Forward a sandbox loopback port to a localhost port on a Desktop computer",
    )
    .argument("<port>", "Sandbox port to listen on (127.0.0.1)", parsePort)
    .option(
      "--remote-port <port>",
      "Port on the computer's localhost; defaults to <port>",
      parsePort,
    )
    .addHelpText(
      "after",
      `
Examples:
  Reach the Mac's dev server at localhost:3000 from the sandbox:
    okou pipe forward 3000 --connection-id <id> &
    curl http://127.0.0.1:3000/

  Sync with an rsync daemon started on the Mac through Desktop Shell:
    okou pipe forward 8730 --connection-id <id> &
    rsync -a ./out/ rsync://127.0.0.1:8730/<module>/

Notes:
  Start the server on the computer first, for example with
  "okou computer-use shell cmd". Only the computer's loopback addresses are
  reachable. Requires Desktop Shell access and okou-gateway or Node.js 22+ on the computer.
  Runs until interrupted or the pipe closes, and reconnects on its own if the
  network drops for up to a minute.`,
    )
    .action(
      withErrorHandler(
        async (
          port: number,
          options: ConnectionOptions & { readonly remotePort?: number },
        ) => {
          const remotePort = options.remotePort ?? port;
          const grant = await createDesktopShellPipeGrant({
            hostId: options.connectionId,
            port: remotePort,
          });
          const clientUrl = buildSignedPipeUrl(grant, "client");
          const hostUrl = buildSignedPipeUrl(grant, "host");
          const connection = await connectPipe(
            clientUrl,
            () => {
              return wakeDesktopHost(
                options.connectionId,
                hostUrl,
                commandOptions.hostScript,
              );
            },
            { log },
          );
          let server: Server;
          try {
            server = await serveForward(
              connection,
              port,
              remotePort,
              log,
              undefined,
              {
                threadId:
                  (grant.threadId ?? process.env.OKOU_CHAT_THREAD_ID?.trim()) ||
                  undefined,
                threadTitle: grant.threadTitle,
              },
            );
          } catch (error) {
            connection.close("Could not bind local forward port");
            throw error;
          }
          log(
            `forwarding 127.0.0.1:${port} -> computer localhost:${remotePort}; press Ctrl+C to stop`,
          );
          const stop = () => {
            connection.close("Forward stopped");
          };
          process.once("SIGINT", stop);
          process.once("SIGTERM", stop);
          try {
            const reason = await connection.waitForClose();
            log(`pipe closed: ${reason}`);
          } finally {
            process.off("SIGINT", stop);
            process.off("SIGTERM", stop);
            server.close();
          }
        },
      ),
    );

  const hostCommand = new Command("host")
    .description(
      "Serve the computer end of a pipe (reads signed pipe URL from stdin)",
    )
    .action(
      withErrorHandler(async () => {
        const url = readFileSync(0, "utf8").trim();
        if (!url) {
          throw new InvalidArgumentError("Expected a signed pipe URL on stdin");
        }
        const reason = await runPipeHost(url, log);
        log(`pipe closed: ${reason}`);
      }),
    );

  return new Command("pipe")
    .description("Forward sandbox ports to servers on a Desktop computer")
    .addCommand(forwardCommand)
    .addCommand(hostCommand, { hidden: true });
}

export const pipeCommand = createPipeCommand();
