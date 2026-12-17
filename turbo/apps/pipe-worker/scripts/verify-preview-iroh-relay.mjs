import { Buffer } from "node:buffer";
import { spawnSync } from "node:child_process";
import console from "node:console";
import {
  createHmac,
  createPrivateKey,
  createPublicKey,
  hkdfSync,
  randomBytes,
} from "node:crypto";
import { request as httpsRequest } from "node:https";
import { join } from "node:path";
import { performance } from "node:perf_hooks";
import process from "node:process";
import { fileURLToPath, URL } from "node:url";

const ED25519_PKCS8_PREFIX = Buffer.from(
  "302e020100300506032b657004220420",
  "hex",
);
const HEX_64_PATTERN = /^[0-9a-f]{64}$/iu;
const PREVIEW_HOST_PATTERN =
  /^okou-pipe-preview-[a-z0-9-]+\.[a-z0-9-]+\.workers\.dev$/u;

function readArg(flag) {
  const index = process.argv.indexOf(flag);
  if (index === -1) return "";
  return process.argv[index + 1] ?? "";
}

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

function derivePipeSigningSecret(masterKeyHex) {
  return Buffer.from(
    hkdfSync(
      "sha256",
      Buffer.from(masterKeyHex, "hex"),
      Buffer.alloc(0),
      "okou-pipe-signing-v1",
      32,
    ),
  );
}

function signControlUrl(origin, pathname, body, expSeconds, signingKey) {
  const exp = String(expSeconds);
  const sig = createHmac("sha256", signingKey)
    .update(`iroh-admit-v1:${pathname}:${exp}:${body}`)
    .digest("base64url");
  return `${origin}${pathname}?exp=${exp}&sig=${sig}`;
}

async function postControl(origin, pathname, payload, ttlSeconds, signingKey) {
  const body = JSON.stringify(payload);
  const exp = Math.floor(Date.now() / 1000) + ttlSeconds;
  const url = signControlUrl(origin, pathname, body, exp, signingKey);
  const res = await globalThis.fetch(url, {
    method: "POST",
    headers: { "Content-Type": "application/json" },
    body,
  });
  if (res.status !== 204) {
    const text = await res.text().catch(() => {
      return "";
    });
    throw new Error(
      `Expected ${pathname} HTTP 204, got ${res.status} (${text.slice(0, 200)})`,
    );
  }
}

async function probeEdge(origin) {
  const pingRes = await globalThis.fetch(`${origin}/ping`);
  const pingBody = await pingRes.text();
  if (pingRes.status !== 200 || pingBody !== "ok") {
    throw new Error(
      `Expected /ping 200 ok, got ${pingRes.status} ${JSON.stringify(pingBody)}`,
    );
  }
  const cfRay = pingRes.headers.get("cf-ray") ?? "unknown";

  const relayRes = await globalThis.fetch(`${origin}/relay`);
  if (relayRes.status !== 426) {
    throw new Error(`Expected plain GET /relay 426, got ${relayRes.status}`);
  }

  const edgeRttsMs = [];
  for (let i = 1; i <= 5; i += 1) {
    const challenge = `cf_preview_probe-${i}`;
    const t0 = performance.now();
    const res = await globalThis.fetch(`${origin}/generate_204`, {
      headers: { "X-Iroh-Challenge": challenge },
    });
    const elapsedMs = Math.round(performance.now() - t0);
    const expected = `response ${challenge}`;
    if (res.status !== 204 || res.headers.get("X-Iroh-Response") !== expected) {
      throw new Error(
        `Unexpected /generate_204 response: ${res.status} ${res.headers.get("X-Iroh-Response")}`,
      );
    }
    edgeRttsMs.push(elapsedMs);
  }
  edgeRttsMs.sort((a, b) => {
    return a - b;
  });
  console.log(
    `[CF-CONTAINER-BENCH] phase=edge_probe url=${origin} cf_ray=${cfRay} edge_min_ms=${edgeRttsMs[0]} edge_p50_ms=${edgeRttsMs[Math.floor(edgeRttsMs.length / 2)]} edge_max_ms=${edgeRttsMs[edgeRttsMs.length - 1]} samples=[${edgeRttsMs.join(",")}]`,
  );
}

function probeRawWebsocketUpgrade(origin) {
  return new Promise((resolve) => {
    const url = new URL(`${origin}/relay`);
    const req = httpsRequest(
      {
        hostname: url.hostname,
        port: 443,
        path: url.pathname,
        method: "GET",
        headers: {
          Upgrade: "websocket",
          Connection: "Upgrade",
          "Sec-WebSocket-Key": randomBytes(16).toString("base64"),
          "Sec-WebSocket-Version": "13",
          "Sec-WebSocket-Protocol": "iroh-relay-v2",
        },
        timeout: 20_000,
      },
      (res) => {
        const chunks = [];
        res.on("data", (chunk) => {
          chunks.push(chunk);
        });
        res.on("end", () => {
          const body = Buffer.concat(chunks).toString("utf8").slice(0, 400);
          console.error(
            `[CF-CONTAINER-DIAG] raw_ws_upgrade status=${res.statusCode} cf_ray=${res.headers["cf-ray"] ?? "none"} body=${JSON.stringify(body)}`,
          );
          resolve();
        });
      },
    );
    req.on("upgrade", (res, socket) => {
      console.error(
        `[CF-CONTAINER-DIAG] raw_ws_upgrade status=${res.statusCode} proto=${res.headers["sec-websocket-protocol"] ?? "none"} cf_ray=${res.headers["cf-ray"] ?? "none"}`,
      );
      socket.destroy();
      resolve();
    });
    req.on("error", (err) => {
      console.error(`[CF-CONTAINER-DIAG] raw_ws_upgrade error=${err.message}`);
      resolve();
    });
    req.end();
  });
}

async function main() {
  const rawUrl = readArg("--url").trim();
  const benchMib = readArg("--bench-mib").trim() || "64";
  const benchRounds = readArg("--bench-rounds").trim() || "2";
  const rawMasterKey = (process.env.SECRETS_ENCRYPTION_KEY ?? "").trim();
  // Immediately clear master key from process.env before spawning child processes.
  delete process.env.SECRETS_ENCRYPTION_KEY;

  if (!rawUrl) {
    throw new Error(
      "Pass --url https://okou-pipe-preview-<ref>.<subdomain>.workers.dev",
    );
  }
  const parsedUrl = new URL(rawUrl);
  if (
    parsedUrl.protocol !== "https:" ||
    !PREVIEW_HOST_PATTERN.test(parsedUrl.hostname)
  ) {
    throw new Error(
      `--url must target an https:// preview pipe-worker, got ${rawUrl}`,
    );
  }
  if (!HEX_64_PATTERN.test(rawMasterKey)) {
    throw new Error("SECRETS_ENCRYPTION_KEY must be 64 hex characters");
  }

  const origin = parsedUrl.origin;
  const signingKey = derivePipeSigningSecret(rawMasterKey);
  const repoRoot = fileURLToPath(new URL("../../../..", import.meta.url));

  // Compile release production okou-node test binary BEFORE admitting endpoints
  // so the Cloudflare Container remains cold until the benchmark starts and
  // control-plane signature TTLs are never consumed by compilation.
  console.log(
    `[preview-iroh-relay] Compiling release production okou-node test binary (no dev-relay)...`,
  );
  const cargoCompile = spawnSync(
    "cargo",
    [
      "test",
      "--release",
      "--locked",
      "-p",
      "okou-node",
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

  await probeEdge(origin);

  const serverId = generateIdentity();
  const clientId = generateIdentity();
  const revokedHostId = generateIdentity();
  const allEndpointIds = [
    serverId.endpointIdHex,
    clientId.endpointIdHex,
    revokedHostId.endpointIdHex,
  ];

  let admitted = false;
  try {
    await postControl(
      origin,
      "/v1/iroh/admit",
      {
        endpointIds: allEndpointIds,
        exp: Math.floor(Date.now() / 1000) + 600,
      },
      60,
      signingKey,
    );
    admitted = true;

    const revokeBody = JSON.stringify({
      endpointId: revokedHostId.endpointIdHex,
    });
    const revokeUrl = signControlUrl(
      origin,
      "/v1/iroh/revoke",
      revokeBody,
      Math.floor(Date.now() / 1000) + 280,
      signingKey,
    );

    console.log(
      `[preview-iroh-relay] Admitted 3 ephemeral endpoints on ${origin}; running cold-start + latency + ${benchMib} MiB x${benchRounds} benchmark + live revoke...`,
    );

    const cargoRun = spawnSync(
      "cargo",
      [
        "test",
        "--release",
        "--locked",
        "-p",
        "okou-node",
        "--test",
        "node_tunnel_v3",
        "preview_cloudflare_container_e2e_and_benchmark",
        "--",
        "--ignored",
        "--nocapture",
      ],
      {
        cwd: join(repoRoot, "crates"),
        stdio: "inherit",
        env: {
          ...process.env,
          OKOU_TEST_EXTERNAL_IROH_RELAY_URL: origin,
          OKOU_TEST_ADMITTED_SERVER_SEED_HEX: serverId.seedHex,
          OKOU_TEST_ADMITTED_CLIENT_SEED_HEX: clientId.seedHex,
          OKOU_TEST_REVOKED_HOST_SEED_HEX: revokedHostId.seedHex,
          OKOU_TEST_REVOKE_HOST_URL: revokeUrl,
          OKOU_TEST_REVOKE_HOST_BODY: revokeBody,
          OKOU_TEST_BENCH_MIB: benchMib,
          OKOU_TEST_BENCH_ROUNDS: benchRounds,
        },
      },
    );
    if (cargoRun.status !== 0) {
      await probeRawWebsocketUpgrade(origin);
      process.exitCode = cargoRun.status ?? 1;
    }
  } finally {
    if (admitted) {
      for (const endpointId of allEndpointIds) {
        try {
          await postControl(
            origin,
            "/v1/iroh/revoke",
            { endpointId },
            60,
            signingKey,
          );
        } catch (error) {
          console.warn(
            `[preview-iroh-relay] Best-effort cleanup revoke failed for ${endpointId.slice(0, 12)}...: ${error instanceof Error ? error.message : String(error)}`,
          );
        }
      }
    }
  }
}

await main();
