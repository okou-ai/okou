// Local Node server for pnpm dev and pnpm start.
import "./instrument";
import { captureException } from "@sentry/node";

import { logger } from "./lib/log";
import { serveWithShutdown } from "./node-server";
import { createProductionApp } from "./production-bootstrap";

function main(): void {
  const L = logger("Server");
  const instanceAbortController = new AbortController();

  const app = createProductionApp(
    instanceAbortController.signal,
    captureException,
  );

  serveWithShutdown(
    {
      fetch: app.fetch,
      port: 3001,
    },
    instanceAbortController,
    (info) => {
      L.debug(`Server is running on http://localhost:${info.port}`);
    },
  );
}

main();
