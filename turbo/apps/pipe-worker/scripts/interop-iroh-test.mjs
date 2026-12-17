import { Buffer } from "node:buffer";
import { spawn, spawnSync } from "node:child_process";
import console from "node:console";
import {
  createHmac,
  createPrivateKey,
  createPublicKey,
  hkdfSync,
  randomBytes,
} from "node:crypto";
import { createServer } from "node:net";
import { join } from "node:path";
import process from "node:process";
import { setTimeout as delay } from "node:timers/promises";
import { fileURLToPath, URL } from "node:url";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";

const ED25519_PKCS8_PREFIX = Buffer.from(
  "302e020100300506032b657004220420",
  "hex",
);

function generateIdentity() {
  const seed = randomBytes(32);
  const privateKey = createPrivateKey({
    key: Buffer.concat([ED25519_PKCS8_PREFIX, seed]),
    format: "der",
    type: "pkcs8",
  });
  const publicKeyDer = createPublicKey(privateKey).export({
    format: "der",
    type: "spki",
  });
  const endpointIdHex = publicKeyDer
    .subarray(publicKeyDer.length - 32)
    .toString("hex");
  return { seedHex: seed.toString("hex"), endpointIdHex };
}

function getFreePort() {
  return new Promise((resolve, reject) => {
    const server = createServer();
    server.unref();
    server.on("error", reject);
    server.listen(0, "127.0.0.1", () => {
      const addr = server.address();
      if (!addr || typeof addr === "string") {
        server.close(() => {
          reject(new Error("Failed to allocate free port"));
        });
        return;
      }
      const { port } = addr;
      server.close(() => {
        resolve(port);
      });
    });
  });
}

async function waitForHttpOk(url, timeoutMs = 15_000) {
  const deadline = Date.now() + timeoutMs;
  let lastError = "timeout";
  while (Date.now() < deadline) {
    try {
      const res = await globalThis.fetch(url);
      if (res.ok) return;
      lastError = `HTTP ${res.status}`;
    } catch (error) {
      lastError = error instanceof Error ? error.message : String(error);
    }
    await delay(150);
  }
  throw new Error(`Timed out waiting for ${url}: ${lastError}`);
}

function readArg(flag) {
  const index = process.argv.indexOf(flag);
  if (index === -1) return "";
  return process.argv[index + 1] ?? "";
}

async function main() {
  const pkgDir = fileURLToPath(new URL("..", import.meta.url));
  const repoRoot = fileURLToPath(new URL("../../../..", import.meta.url));
  const distPath = join(pkgDir, "dist", "index.js");

  const dockerImage = readArg("--docker-image");
  const relayBin = readArg("--relay-bin");
  if (!dockerImage && !relayBin) {
    throw new Error(
      "Pass --docker-image <image> (CI container test) or --relay-bin <path> (local upstream binary)",
    );
  }

  const serverId = generateIdentity();
  const clientId = generateIdentity();
  const revokedHostId = generateIdentity();
  const signingSecret = randomBytes(32).toString("hex");
  const bearerToken = Buffer.from(
    hkdfSync(
      "sha256",
      Buffer.from(signingSecret, "hex"),
      Buffer.alloc(0),
      "okou-iroh-relay-container-auth-v1",
      32,
    ),
  ).toString("hex");

  const authPort = await getFreePort();
  const relayPort = await getFreePort();
  const metricsPort = await getFreePort();
  const relayOrigin = `http://127.0.0.1:${relayPort}`;
  const canonicalUrl = `${relayOrigin}/`;

  // Run the real pipe-worker (IrohRelay DO) in Miniflare as the authoritative
  // [access.http] server for upstream iroh-relay.
  const mf = new Miniflare(
    convertV4MiniflareOptions({
      name: "pipe-worker-iroh-auth-interop",
      host: "127.0.0.1",
      port: authPort,
      scriptPath: distPath,
      modulesRoot: join(pkgDir, "dist"),
      modules: true,
      compatibilityDate: "2026-09-03",
      telemetry: { enabled: false },
      cf: false,
      bindings: {
        PIPE_SIGNING_SECRET: signingSecret,
        IROH_RELAY_ENABLED: "true",
        IROH_RELAY_CANONICAL_URLS: canonicalUrl,
      },
      durableObjects: {
        IROH_RELAY: { className: "IrohRelay", useSQLite: true },
        NODE_RENDEZVOUS: { className: "NodeRendezvous", useSQLite: true },
        PIPE_RENDEZVOUS: { className: "PipeRendezvous", useSQLite: true },
      },
    }),
  );

  let relayProc = null;
  let containerName = "";
  let tempCfgPath = "";
  try {
    const cargoCompile = spawnSync(
      "cargo",
      [
        "test",
        "--locked",
        "-p",
        "okou-node",
        "--features",
        "dev-relay",
        "--test",
        "node_tunnel_v3",
        "--no-run",
      ],
      {
        cwd: join(repoRoot, "crates"),
        stdio: "inherit",
      },
    );
    if (cargoCompile.status !== 0) {
      process.exitCode = cargoCompile.status ?? 1;
      return;
    }

    const authOrigin = (await mf.ready).origin;

    // Admit the legitimate server, client, and a second host that will be revoked
    // mid-session to verify: (a) active sessions of other users stay intact and
    // iroh-relay does NOT restart, and (b) the revoked device is rejected on reconnect.
    const exp = String(Math.floor(Date.now() / 1000) + 60);
    const body = JSON.stringify({
      endpointIds: [
        serverId.endpointIdHex,
        clientId.endpointIdHex,
        revokedHostId.endpointIdHex,
      ],
      exp: Math.floor(Date.now() / 1000) + 600,
    });
    const sig = createHmac("sha256", Buffer.from(signingSecret, "hex"))
      .update(`iroh-admit-v1:/v1/iroh/admit:${exp}:${body}`)
      .digest("base64url");
    const admitRes = await globalThis.fetch(
      `${authOrigin}/v1/iroh/admit?exp=${exp}&sig=${sig}`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body,
      },
    );
    if (admitRes.status !== 204) {
      throw new Error(`Expected /v1/iroh/admit 204, got ${admitRes.status}`);
    }

    const revokeExp = String(Math.floor(Date.now() / 1000) + 240);
    const revokeBody = JSON.stringify({
      endpointId: revokedHostId.endpointIdHex,
    });
    const revokeSig = createHmac("sha256", Buffer.from(signingSecret, "hex"))
      .update(`iroh-admit-v1:/v1/iroh/revoke:${revokeExp}:${revokeBody}`)
      .digest("base64url");
    const revokeUrl = `${authOrigin}/v1/iroh/revoke?exp=${revokeExp}&sig=${revokeSig}`;

    const relayEnv = {
      IROH_RELAY_PORT: String(relayPort),
      IROH_RELAY_METRICS_PORT: String(metricsPort),
      IROH_RELAY_AUTH_URL: `${authOrigin}/v1/iroh/authorize`,
      IROH_RELAY_HTTP_BEARER_TOKEN: bearerToken,
      IROH_RELAY_CANONICAL_URLS: canonicalUrl,
      IROH_RELAY_RATE_LIMIT_BPS: String(64 * 1024 * 1024),
      IROH_RELAY_RATE_LIMIT_BURST: String(16 * 1024 * 1024),
    };

    if (dockerImage) {
      containerName = `okou-iroh-relay-interop-${randomBytes(4).toString("hex")}`;
      const args = [
        "run",
        "--rm",
        "--name",
        containerName,
        "--network",
        "host",
      ];
      for (const [key, value] of Object.entries(relayEnv)) {
        args.push("-e", `${key}=${value}`);
      }
      args.push(dockerImage);
      relayProc = spawn("docker", args, { stdio: "inherit" });
    } else {
      const entrypointPath = join(pkgDir, "relay-entrypoint.sh");
      // Point relay-entrypoint.sh's binary path or run iroh-relay with generated config.
      const cfgPath = `/tmp/okou-iroh-relay-interop-${relayPort}.toml`;
      tempCfgPath = cfgPath;
      const { writeFileSync } = await import("node:fs");
      writeFileSync(
        cfgPath,
        [
          "enable_relay = true",
          `http_bind_addr = "127.0.0.1:${relayPort}"`,
          "enable_quic_addr_discovery = false",
          "enable_metrics = true",
          `metrics_bind_addr = "127.0.0.1:${metricsPort}"`,
          `relay_urls = ["${canonicalUrl}"]`,
          "",
          "[access.http]",
          `url = "${relayEnv.IROH_RELAY_AUTH_URL}"`,
          "",
          "[limits.client.rx]",
          `bytes_per_second = ${relayEnv.IROH_RELAY_RATE_LIMIT_BPS}`,
          `max_burst_bytes = ${relayEnv.IROH_RELAY_RATE_LIMIT_BURST}`,
          "",
        ].join("\n"),
      );
      void entrypointPath;
      relayProc = spawn(relayBin, ["--config-path", cfgPath], {
        stdio: "inherit",
        env: { ...process.env, ...relayEnv },
      });
    }

    await waitForHttpOk(`${relayOrigin}/ping`);

    const chalRes = await globalThis.fetch(`${relayOrigin}/generate_204`, {
      headers: { "X-Iroh-Challenge": "interop_probe-1" },
    });
    if (
      chalRes.status !== 204 ||
      chalRes.headers.get("X-Iroh-Response") !== "response interop_probe-1"
    ) {
      throw new Error(
        `Unexpected /generate_204 response: ${chalRes.status} ${chalRes.headers.get("X-Iroh-Response")}`,
      );
    }

    console.log(
      `[interop] Upstream iroh-relay 1.7.0 ready at ${relayOrigin} (auth=${authOrigin}/v1/iroh/authorize, admitted server=${serverId.endpointIdHex.slice(0, 12)}... client=${clientId.endpointIdHex.slice(0, 12)}...)`,
    );

    const cargo = spawnSync(
      "cargo",
      [
        "test",
        "--locked",
        "-p",
        "okou-node",
        "--features",
        "dev-relay",
        "--test",
        "node_tunnel_v3",
        "external_iroh_relay_interop_meta_exec_fs_and_unauthorized_rejection",
        "--",
        "--ignored",
        "--nocapture",
      ],
      {
        cwd: join(repoRoot, "crates"),
        stdio: "inherit",
        env: {
          ...process.env,
          OKOU_TEST_EXTERNAL_IROH_RELAY_URL: relayOrigin,
          OKOU_TEST_ADMITTED_SERVER_SEED_HEX: serverId.seedHex,
          OKOU_TEST_ADMITTED_CLIENT_SEED_HEX: clientId.seedHex,
          OKOU_TEST_REVOKED_HOST_SEED_HEX: revokedHostId.seedHex,
          OKOU_TEST_REVOKE_HOST_URL: revokeUrl,
          OKOU_TEST_REVOKE_HOST_BODY: revokeBody,
        },
      },
    );
    if (cargo.status !== 0) {
      process.exitCode = cargo.status ?? 1;
    }
  } finally {
    if (containerName) {
      spawnSync("docker", ["rm", "-f", containerName], { stdio: "ignore" });
    }
    if (relayProc && !relayProc.killed) {
      relayProc.kill("SIGTERM");
    }
    if (tempCfgPath) {
      try {
        const { unlinkSync } = await import("node:fs");
        unlinkSync(tempCfgPath);
      } catch {
        // Ignore best-effort temp config cleanup failures.
      }
    }
    await mf.dispose();
  }
}

await main();
