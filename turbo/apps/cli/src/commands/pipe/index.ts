import { Command, InvalidArgumentError } from "commander";
import { withErrorHandler } from "../../lib/command/with-error-handler";
import {
  connectPipe,
  runRemoteExec,
  serveForward,
} from "../../lib/pipe/client";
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

const rshCommand = addRemoteConnectionOption(new Command("rsh"), "Desktop")
  .description(
    "Remote-shell transport for rsync -e: runs rsync's server side on a Desktop computer",
  )
  .argument("<host>", "Host label from the rsync path (for example mac)")
  .argument("<command...>", "Remote rsync server command supplied by rsync")
  // rsync appends its own server options after the host label.
  .allowUnknownOption()
  .addHelpText(
    "after",
    `
Examples:
  Push sandbox files to the Mac:
    rsync -av -e "okou pipe rsh --connection-id <id>" ./out/ mac:~/project/out/

  Pull Mac files into the sandbox:
    rsync -av -e "okou pipe rsh --connection-id <id>" mac:~/project/ ./project/

Notes:
  Requires Desktop Shell access and Node.js 22+ on the computer. Remote paths
  are relative to the Mac home directory. Each rsync run opens its own pipe,
  which reconnects and resumes on its own if the network drops for up to a
  minute.`,
  )
  .action(
    withErrorHandler(
      async (_host: string, command: string[], options: ConnectionOptions) => {
        const connection = await connectPipe(
          (pipeUrl) => {
            return wakeDesktopHost(options.connectionId, pipeUrl);
          },
          { log },
        );
        // Close the pipe explicitly when rsync goes away; otherwise the relay
        // treats the silence as a drop and holds the computer's end open
        // while waiting for a reconnect.
        const stop = (reason: string) => {
          return () => {
            connection.close(reason);
          };
        };
        process.stdout.on("error", stop("rsync closed the transport"));
        process.once("SIGINT", stop("Interrupted"));
        process.once("SIGTERM", stop("Terminated"));
        process.once("SIGHUP", stop("Hung up"));
        try {
          process.exitCode = await runRemoteExec(connection, command, {
            stdin: process.stdin,
            stdout: process.stdout,
            stderr: process.stderr,
          });
        } finally {
          connection.close();
          process.stdin.destroy();
        }
      },
    ),
  );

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
    okou pipe forward 3000 --connection-id <id>
    curl http://127.0.0.1:3000/

Notes:
  Runs until interrupted or the pipe closes. Only the computer's loopback
  addresses are reachable.`,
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
    "Serve the computer end of a pipe (started on the computer by rsh/forward)",
  )
  .argument("<url>", "Pipe relay URL")
  .action(
    withErrorHandler(async (url: string) => {
      const reason = await runPipeHost(url, log);
      log(`pipe closed: ${reason}`);
    }),
  );

export const pipeCommand = new Command("pipe")
  .description(
    "Stream files and ports between the sandbox and a Desktop computer",
  )
  .addCommand(rshCommand)
  .addCommand(forwardCommand)
  .addCommand(hostCommand, { hidden: true });
