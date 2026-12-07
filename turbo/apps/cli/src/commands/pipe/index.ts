import { Command, InvalidArgumentError } from "commander";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import { connectPipe, serveForward } from "../../lib/pipe/client";
import { runPipeHost } from "../../lib/pipe/host";
import { addRemoteConnectionOption } from "../remote-connection-option";
import { wakeDesktopHost } from "./wake";

interface ConnectionOptions {
  readonly connectionId?: string;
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
  reachable. Requires Desktop Shell access and Node.js 22+ on the computer.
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
        const connection = await connectPipe(
          (pipeUrl) => {
            return wakeDesktopHost(options.connectionId, pipeUrl);
          },
          { log },
        );
        const server = await serveForward(connection, port, remotePort, log);
        log(
          `forwarding 127.0.0.1:${port} -> computer localhost:${remotePort}; press Ctrl+C to stop`,
        );
        const stop = () => {
          connection.close("Forward stopped");
        };
        process.once("SIGINT", stop);
        process.once("SIGTERM", stop);
        const reason = await connection.waitForClose();
        server.close();
        log(`pipe closed: ${reason}`);
      },
    ),
  );

const hostCommand = new Command("host")
  .description(
    "Serve the computer end of a pipe (started on the computer by forward)",
  )
  .argument("<url>", "Pipe relay URL")
  .action(
    withErrorHandler(async (url: string) => {
      const reason = await runPipeHost(url, log);
      log(`pipe closed: ${reason}`);
    }),
  );

export const pipeCommand = new Command("pipe")
  .description("Forward sandbox ports to servers on a Desktop computer")
  .addCommand(forwardCommand)
  .addCommand(hostCommand, { hidden: true });
