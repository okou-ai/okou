import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { once } from "node:events";
import { createServer } from "node:http";

const proxyAnswer = "Answered by the smoke proxy";

const proxy = createServer((_request, response) => {
  response.writeHead(500, { "content-type": "application/json" });
  response.end(
    JSON.stringify({ error: { message: proxyAnswer, code: "SMOKE_PROXY" } }),
  );
});
proxy.listen(0, "127.0.0.1");
await once(proxy, "listening");
const proxyUrl = `http://127.0.0.1:${proxy.address().port}`;

const stderr = await new Promise((resolve) => {
  execFile(
    "okou",
    ["credit"],
    {
      env: {
        PATH: process.env.PATH,
        HTTP_PROXY: proxyUrl,
        HTTPS_PROXY: proxyUrl,
        // .invalid never resolves, so only the proxy can answer the request.
        OKOU_API_BACKEND_URL: "http://okou-api.invalid",
        OKOU_TOKEN: "smoke-token",
      },
      timeout: 10_000,
    },
    (_error, _stdout, commandStderr) => {
      resolve(commandStderr);
    },
  );
});
proxy.closeAllConnections();
proxy.close();

assert(
  stderr.includes(proxyAnswer),
  `Packaged CLI did not send its request through the proxy:\n${stderr}`,
);
console.log("Smoke-tested packaged CLI requests through an HTTP proxy");
