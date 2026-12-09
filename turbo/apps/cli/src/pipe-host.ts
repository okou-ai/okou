// Self-contained `okou pipe` host for a user's computer. `okou pipe forward`
// copies this bundle through Desktop Shell and passes the signed pipe URL over
// stdin (never in process argv); it needs only Node.js 22+ and exits when the
// pipe closes.
import { readFileSync } from "node:fs";
import { runPipeHost } from "./lib/pipe/host";

function log(message: string): void {
  console.error(`${new Date().toISOString()} okou pipe host: ${message}`);
}

const url = readFileSync(0, "utf8").trim();
if (!url) {
  log("usage: pipe-host.js (reads signed pipe URL from stdin)");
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
