import { createServer } from "node:http";
import { consumeCodexResetCredit, runProbeUsage } from "./probe-runner.mjs";

const PORT = Number(process.env.PORT ?? "8080");
const MAX_BODY_BYTES = 256 * 1024;

function readJsonBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let total = 0;
    req.on("data", (chunk) => {
      total += chunk.length;
      if (total > MAX_BODY_BYTES) {
        reject(new Error("Payload too large"));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on("end", () => {
      try {
        resolve(JSON.parse(Buffer.concat(chunks).toString("utf8")));
      } catch {
        reject(new Error("Invalid JSON body"));
      }
    });
    req.on("error", reject);
  });
}

function sendJson(res, status, body) {
  const payload = JSON.stringify(body);
  res.writeHead(status, {
    "content-type": "application/json; charset=utf-8",
    "content-length": Buffer.byteLength(payload),
  });
  res.end(payload);
}

const server = createServer(async (req, res) => {
  const url = new URL(req.url ?? "/", "http://127.0.0.1");

  if (req.method === "GET" && url.pathname === "/healthz") {
    sendJson(res, 200, { ok: true });
    return;
  }

  if (req.method !== "POST") {
    sendJson(res, 405, { error: "Method not allowed" });
    return;
  }

  let body;
  try {
    body = await readJsonBody(req);
  } catch (error) {
    sendJson(res, 400, {
      error: error instanceof Error ? error.message : "Bad request",
    });
    return;
  }

  try {
    if (url.pathname === "/v1/probe/usage") {
      const result = await runProbeUsage(body);
      sendJson(res, 200, result);
      return;
    }
    if (url.pathname === "/v1/probe/codex-reset-credit/consume") {
      const result = await consumeCodexResetCredit(body);
      sendJson(res, 200, result);
      return;
    }
    sendJson(res, 404, { error: "Not found" });
  } catch (error) {
    sendJson(res, 500, {
      status: "error",
      errorCode: "internal_error",
      message: error instanceof Error ? error.message : "Probe server error",
    });
  }
});

server.listen(PORT, "0.0.0.0", () => {
  console.log(`subscription-probe-container listening on :${PORT}`);
});
