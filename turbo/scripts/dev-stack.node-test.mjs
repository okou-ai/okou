import assert from "node:assert/strict";
import { execFileSync, spawn, spawnSync } from "node:child_process";
import { once } from "node:events";
import { mkdtemp, mkdir, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const server = fileURLToPath(
  new URL("../apps/api/scripts/dev-server.mjs", import.meta.url),
);

function probeLoopback(port, pathname) {
  const url = new URL("http://127.0.0.1");
  url.port = String(port);
  url.pathname = pathname;
  return fetch(url, { redirect: "error" });
}

test(
  "full development starts a local relay and delivers only core cron requests to the API",
  { timeout: 30000 },
  async (t) => {
    const root = await mkdtemp(join(tmpdir(), "okou-local-"));
    const cwd = join(root, "apps/api");
    const bin = join(cwd, "node_modules/.bin");
    await mkdir(bin, { recursive: true });
    await writeFile(
      join(cwd, ".env.local"),
      [
        "ENV=development",
        "STRIPE_SECRET_KEY=sk_test_example",
        "SECRETS_ENCRYPTION_KEY=" + "ab".repeat(32),
      ].join("\n"),
    );
    const paths = [
      "process-usage-events",
      "project-chat-event-search",
      "reconcile-image-generations",
    ];
    const crons = [...paths, "execute-workflow-automations"].map((name) => ({
      path: "/api/cron/" + name,
      schedule: "* * * * * *",
    }));
    await writeFile(join(cwd, "vercel.json"), JSON.stringify({ crons }));
    const executable = (name, body) =>
      writeFile(join(bin, name), "#!/usr/bin/env node\n" + body, {
        mode: 0o700,
      });
    await executable(
      "stripe",
      `
    if (process.env.STRIPE_API_KEY !== "sk_test_example" ||
        !process.argv.includes("--all-snapshot")) process.exit(1);
    console.error("Ready! Your webhook signing secret is whsec_example (^C to quit)");
    console.log("<--  [200] POST http://127.0.0.1:3001/api/webhooks/stripe");
    setInterval(() => {}, 60000);
  `,
    );
    await executable(
      "clerk",
      `
    if (process.argv.includes("token")) console.log("c_1234567890");
    else {
      console.log(JSON.stringify({type:"ready",relay_url:"https://relay.example.test/endpoint"}));
      console.log(JSON.stringify({type:"event",body_b64:"private-payload",forward_status:401}));
      setInterval(() => {}, 60000);
    }
  `,
    );
    await executable(
      "tsx",
      `
    const env=process.env;
    if (env.STRIPE_WEBHOOK_SECRET !== "whsec_example" ||
        env.FAL_WEBHOOK_BASE_URL !== "https://tunnel.example.test" ||
        env.OKOU_PIPE_RELAY_URL !== "wss://tunnel.example.test" ||
        !env.CRON_SECRET) process.exit(1);
    require("node:http").createServer((req,res) => {
      if (req.headers.authorization !== "Bearer "+env.CRON_SECRET) res.writeHead(401);
      res.end();
    }).listen(3001,"127.0.0.1");
  `,
    );
    const unsafe = spawnSync(
      process.execPath,
      [server, "https://tunnel.example.test"],
      {
        cwd,
        env: { STRIPE_SECRET_KEY: "sk_live_example" },
        encoding: "utf8",
        timeout: 5000,
      },
    );
    assert.match(unsafe.stderr, /requires a Stripe test key/);
    assert.doesNotMatch(unsafe.stderr, /sk_live_example/);

    const child = spawn(
      process.execPath,
      [server, "https://tunnel.example.test"],
      {
        cwd,
        env: { PATH: bin + ":" + process.env.PATH, HOME: root },
        stdio: ["ignore", "pipe", "pipe"],
      },
    );
    const closed = once(child, "close");
    t.after(async () => {
      child.kill();
      await closed;
      await rm(root, { recursive: true, force: true });
    });
    let log = "";
    child.stderr.on("data", (data) => {
      log += data;
    });
    const ready = Promise.withResolvers();
    child.stdout.on("data", (data) => {
      log += data;
      if (paths.every((path) => log.includes(path + "] HTTP 200")))
        ready.resolve();
    });
    await Promise.race([ready.promise, closed.then(() => assert.fail(log))]);
    const status = await readFile(join(root, ".dev-services.json"), "utf8");
    assert.match(status, /last delivery HTTP 401/);
    assert.match(status, /last delivery HTTP 200/);
    assert.doesNotMatch(
      status + log,
      /whsec_example|private-payload|execute-workflow-automations/,
    );
    assert.equal(
      await readFile(join(root, ".dev-clerk-webhook-url"), "utf8"),
      "https://relay.example.test/endpoint",
    );

    const response = await probeLoopback(8788, "/healthz");
    assert.equal(response.status, 200);
    assert.equal(await response.text(), "ok");

    // The lean CI toolchain has workerd. The development image adds Caddy.
    await t.test(
      "Caddy routes the relay and blocks public cron",
      {
        skip: spawnSync("caddy", ["version"]).error?.code === "ENOENT",
      },
      async () => {
        // Keep Caddy's admin socket local to this test and use the real ingress.
        const config = join(root, "Caddyfile");
        const admin = "unix/" + join(root, "admin.sock");
        const ingress = fileURLToPath(
          new URL("../packages/proxy/Caddyfile.tunnel", import.meta.url),
        );
        await writeFile(config, `{\n admin ${admin}\n}\nimport "${ingress}"\n`);
        execFileSync("caddy", ["start", "--config", config], {
          stdio: "ignore",
          env: { ...process.env, HOME: root },
        });
        try {
          const ingressProbe = (path) => probeLoopback(3043, path);
          assert.equal((await ingressProbe("/_dev/ready")).status, 204);
          assert.equal(await (await ingressProbe("/healthz")).text(), "ok");
          assert.equal((await ingressProbe("/health")).status, 401);
          assert.equal(
            (await ingressProbe("/api/cron/process-usage-events")).status,
            404,
          );
        } finally {
          execFileSync("caddy", ["stop", "--address", admin], {
            stdio: "ignore",
          });
        }
      },
    );
    child.kill();
    assert.deepEqual(await closed, [0, null]);
    assert.equal(
      await readFile(join(root, ".dev-clerk-webhook-token"), "utf8"),
      "c_1234567890",
    );
    await assert.rejects(readFile(join(root, ".dev-services.json")), {
      code: "ENOENT",
    });
  },
);
