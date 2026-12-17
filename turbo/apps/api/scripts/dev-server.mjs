// Full development stack. Own the API, its listeners and the local relay together.
import { Buffer } from "node:buffer";
import { spawn, execFileSync } from "node:child_process";
import { hkdfSync, randomBytes } from "node:crypto";
import {
  existsSync,
  readFileSync,
  renameSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import process from "node:process";
import { createInterface } from "node:readline";
import { clearTimeout, setTimeout } from "node:timers";
import { fileURLToPath, URL } from "node:url";
import { parseEnv, stripVTControlCharacters } from "node:util";
import { Cron } from "croner";

const tunnel = new URL(process.argv[2]);
const env = { ...parseEnv(readFileSync(".env.local", "utf8")), ...process.env };
if (
  env.ENV !== "development" ||
  tunnel.protocol !== "https:" ||
  tunnel.origin !== process.argv[2]
) {
  throw new Error("Expected a development API and an HTTPS tunnel origin");
}
if (!/^(sk|rk)_test_/.test(env.STRIPE_SECRET_KEY)) {
  throw new Error("Local billing requires a Stripe test key");
}

const statePath = "../../.dev-services.json";
const tokenPath = "../../.dev-clerk-webhook-token";
const relayPath = "../../.dev-clerk-webhook-url";
const status = { pid: process.pid, tunnel: tunnel.origin };
function report(service, message) {
  if (shutdown.signal.aborted) {
    return;
  }
  status[service] = message;
  writeFileSync(statePath + ".tmp", JSON.stringify(status), { mode: 0o600 });
  renameSync(statePath + ".tmp", statePath);
  process.stdout.write(`[${service}] ${message}\n`);
}

const children = new Set();
const stopped = Promise.withResolvers();
const jobs = [];
const shutdown = new globalThis.AbortController();
const cronSecret = randomBytes(32).toString("hex");
for (const signal of ["SIGINT", "SIGTERM"]) {
  process.on(signal, () => {
    stopped.resolve();
  });
}

function run(command, args, options) {
  const child = spawn(command, args, options);
  children.add(child);
  child.on("error", (error) => {
    stopped.resolve(new Error(`${command} failed (${error.code})`));
  });
  child.on("exit", (code, signal) => {
    children.delete(child);
    stopped.resolve(new Error(`${command} exited (${signal ?? code})`));
  });
  return child;
}

function startPipe() {
  const key = env.SECRETS_ENCRYPTION_KEY;
  if (!/^[0-9a-f]{64}$/i.test(key)) {
    throw new Error("Expected a development SECRETS_ENCRYPTION_KEY");
  }
  const secret = hkdfSync(
    "sha256",
    Buffer.from(key, "hex"),
    "",
    "okou-pipe-signing-v1",
    32,
  );
  const script = new URL("../../../scripts/dev-pipe.mjs", import.meta.url);
  const child = run(process.execPath, [fileURLToPath(script)], {
    env: {
      PATH: process.env.PATH,
      HOME: process.env.HOME,
      PIPE_SIGNING_SECRET: Buffer.from(secret).toString("hex"),
    },
    stdio: ["ignore", "inherit", "inherit", "ipc"],
  });
  return new Promise((resolve) => {
    child.once("message", () => {
      report("Pipe", "local Worker ready");
      resolve();
    });
  });
}

// CLI output includes endpoint secrets and complete payloads. Retain only
// readiness and the HTTP status returned by our signature-verifying routes.
function listen(command, args, extraEnv, parse) {
  const ready = Promise.withResolvers();
  const child = run(command, args, {
    env: { ...process.env, ...extraEnv },
    stdio: ["ignore", "pipe", "pipe"],
  });
  for (const input of [child.stdout, child.stderr]) {
    const lines = createInterface({ input });
    lines.on("line", (line) => {
      if (shutdown.signal.aborted) {
        return;
      }
      try {
        parse(stripVTControlCharacters(line), ready.resolve);
      } catch {
        stopped.resolve(new Error(`Cannot read ${command} listener status`));
      }
    });
  }
  return ready.promise;
}

function stripe() {
  return listen(
    "stripe",
    [
      "listen",
      "--all-snapshot",
      "--forward-to",
      "http://127.0.0.1:3001/api/webhooks/stripe",
    ],
    { STRIPE_API_KEY: env.STRIPE_SECRET_KEY },
    (line, ready) => {
      const secret = /Ready!.*webhook signing secret is (whsec_\w+)/.exec(
        line,
      )?.[1];
      if (secret) {
        report("Stripe", "listening (test)");
        ready(secret);
      }
      const code = /<--\s+\[(\d+)\]/.exec(line)?.[1];
      if (code) {
        report("Stripe webhook", `last delivery HTTP ${code}`);
      }
    },
  );
}

function clerk() {
  const bin = "./node_modules/.bin/clerk";
  if (!existsSync(tokenPath)) {
    const token = execFileSync(bin, ["webhooks", "token"], {
      encoding: "utf8",
    }).trim();
    writeFileSync(tokenPath, token, { flag: "wx", mode: 0o600 });
  }
  const args = [
    "webhooks",
    "listen",
    "--json",
    "--token",
    readFileSync(tokenPath, "utf8").trim(),
    "--forward-to",
    "http://127.0.0.1:3001/api/webhooks/clerk",
  ];
  return listen(bin, args, {}, (line, ready) => {
    if (!line.startsWith("{")) {
      return;
    }
    const event = JSON.parse(line);
    if (event.type === "ready") {
      writeFileSync(relayPath, event.relay_url, { mode: 0o600 });
      report(
        "Clerk",
        "listening (register the URL in turbo/.dev-clerk-webhook-url)",
      );
      ready();
    } else if (event.type === "event") {
      const code = event.forward_status;
      report(
        "Clerk webhook",
        Number.isInteger(code)
          ? `last delivery HTTP ${code}`
          : "API unreachable",
      );
    } else if (event.type === "reconnecting") {
      report("Clerk", "reconnecting");
    }
  });
}

function schedule() {
  const core = new Set([
    "/api/cron/process-usage-events",
    "/api/cron/project-chat-event-search",
    "/api/cron/reconcile-image-generations",
  ]);
  const { crons } = JSON.parse(readFileSync("vercel.json", "utf8"));
  for (const { path, schedule } of crons) {
    if (!core.has(path)) {
      continue;
    }
    const job = new Cron(
      schedule,
      { timezone: "UTC", protect: true },
      async () => {
        try {
          const response = await globalThis.fetch(
            `http://127.0.0.1:3001${path}`,
            {
              headers: { Authorization: `Bearer ${cronSecret}` },
              redirect: "error",
              signal: globalThis.AbortSignal.any([
                shutdown.signal,
                globalThis.AbortSignal.timeout(55_000),
              ]),
            },
          );
          await response.arrayBuffer();
          report(path, `HTTP ${response.status}`);
        } catch (error) {
          if (shutdown.signal.aborted) {
            return;
          }
          report(path, `request failed (${error.name})`);
        }
      },
    );
    jobs.push(job);
    report(path, `scheduled ${schedule} UTC`);
  }
}

try {
  rmSync(relayPath, { force: true });
  report("Pipe", "starting");
  report(
    "Private R2",
    env.R2_PRIVATE_ARTIFACTS_BUCKET_NAME &&
      env.R2_PRIVATE_ARTIFACTS_ACCESS_KEY_ID &&
      env.R2_PRIVATE_ARTIFACTS_SECRET_ACCESS_KEY
      ? "configured"
      : "missing credentials",
  );
  report(
    "Browser",
    env.OKOU_BROWSER_USE_EXTENSION_ID
      ? "extension configured"
      : "missing extension ID",
  );
  report("fal", env.FAL_KEY ? "tunnel callback configured" : "missing API key");
  report("Stripe", "starting");
  report("Clerk", "starting");
  const deadline = setTimeout(() => {
    stopped.resolve(new Error("Timed out starting local services"));
  }, 30_000);
  try {
    const result = await Promise.race([
      stopped.promise,
      Promise.all([stripe(), clerk(), startPipe()]),
    ]);
    if (result instanceof Error) {
      throw result;
    }
    if (result) {
      const [secret] = result;
      run("tsx", ["watch", "--env-file=.env.local", "src/server.ts"], {
        stdio: "inherit",
        env: {
          ...process.env,
          OKOU_DEBUG: "*",
          STRIPE_WEBHOOK_SECRET: secret,
          CRON_SECRET: cronSecret,
          OKOU_PIPE_RELAY_URL: `wss://${tunnel.host}`,
          FAL_WEBHOOK_BASE_URL: tunnel.origin,
          FEISHU_CALLBACK_BASE_URL: tunnel.origin,
          FINICITY_WEBHOOK_BASE_URL: tunnel.origin,
        },
      });
      schedule();
    }
  } finally {
    clearTimeout(deadline);
  }
  const error = await stopped.promise;
  if (error) {
    throw error;
  }
} finally {
  shutdown.abort();
  for (const job of jobs) {
    job.stop();
  }
  for (const child of children) {
    child.kill();
  }
  rmSync(relayPath, { force: true });
  rmSync(statePath, { force: true });
}
