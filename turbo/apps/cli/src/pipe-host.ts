// Self-contained `okou pipe` host for a user's computer. `okou pipe rsh` and
// `okou pipe forward` copy this bundle through Desktop Shell and start it with
// the pipe URL; it needs only Node.js 22+ and exits when the pipe closes.
import { runPipeHost } from "./lib/pipe/host";

function log(message: string): void {
  console.error(`${new Date().toISOString()} okou pipe host: ${message}`);
}

const url = process.argv[2];
if (!url) {
  log("usage: pipe-host.js <pipe-url>");
  process.exit(2);
}

runPipeHost(url, log).then(
  (reason) => {
    log(`closed: ${reason}`);
    process.exit(0);
  },
  (error: unknown) => {
    log(error instanceof Error ? error.message : String(error));
    process.exit(1);
  },
);
