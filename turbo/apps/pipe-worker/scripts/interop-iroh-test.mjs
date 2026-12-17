import { Buffer } from "node:buffer";
import { spawnSync } from "node:child_process";
import console from "node:console";
import {
  createHmac,
  createPrivateKey,
  createPublicKey,
  randomBytes,
} from "node:crypto";
import { join } from "node:path";
import process from "node:process";
import { fileURLToPath, URL } from "node:url";
import { convertV4MiniflareOptions, Miniflare } from "miniflare";

const ED25519_PKCS8_PREFIX = Buffer.from(
  "302e020100300506032b657004220420",
  "hex",
);

async function main() {
  const pkgDir = fileURLToPath(new URL("..", import.meta.url));
  const repoRoot = fileURLToPath(new URL("../../../..", import.meta.url));
  const distPath = join(pkgDir, "dist", "index.js");

  // Deterministic server Ed25519 seed for this run; derive raw 32-byte public key (EndpointId).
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
  const serverEndpointIdHex = publicKeyDer
    .subarray(publicKeyDer.length - 32)
    .toString("hex");
  const signingSecret = randomBytes(32).toString("hex");

  // Pick a fixed free local port so we can configure IROH_RELAY_CANONICAL_URLS
  // up front (testing true URL-bound `iroh-relay-v3` negotiation!).
  const probe = new Miniflare(
    convertV4MiniflareOptions({
      name: "pipe-worker-iroh-port-probe",
      host: "127.0.0.1",
      script: "export default { fetch() { return new Response('ok'); } }",
      modules: true,
      compatibilityDate: "2026-09-03",
      telemetry: { enabled: false },
    }),
  );
  const probeOrigin = await probe.ready;
  const port = Number(probeOrigin.port);
  await probe.dispose();

  const canonicalUrl = `http://127.0.0.1:${port}/`;
  const mf = new Miniflare(
    convertV4MiniflareOptions({
      name: "pipe-worker-iroh-interop",
      host: "127.0.0.1",
      port,
      scriptPath: distPath,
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

  try {
    const origin = await mf.ready;
    const relayOrigin = origin.origin;

    // Verify /ping and /generate_204 before starting Rust endpoints.
    const pingRes = await globalThis.fetch(`${relayOrigin}/ping`);
    if (pingRes.status !== 200) {
      throw new Error(`Expected /ping 200, got ${pingRes.status}`);
    }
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

    // Admit ONLY the server EndpointId via signed POST /v1/iroh/admit.
    const exp = String(Math.floor(Date.now() / 1000) + 60);
    const body = JSON.stringify({
      endpointIds: [serverEndpointIdHex],
      exp: Math.floor(Date.now() / 1000) + 600,
    });
    const sig = createHmac("sha256", Buffer.from(signingSecret, "hex"))
      .update(`iroh-admit-v1:/v1/iroh/admit:${exp}:${body}`)
      .digest("base64url");
    const admitRes = await globalThis.fetch(
      `${relayOrigin}/v1/iroh/admit?exp=${exp}&sig=${sig}`,
      {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body,
      },
    );
    if (admitRes.status !== 204) {
      throw new Error(`Expected /v1/iroh/admit 204, got ${admitRes.status}`);
    }

    console.log(
      `[interop] Miniflare pipe-worker iroh-relay-v3 ready at ${relayOrigin} (admitted server ${serverEndpointIdHex.slice(0, 12)}...)`,
    );

    const cargo = spawnSync(
      "cargo",
      [
        "test",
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
          OKOU_TEST_ADMITTED_SERVER_SEED_HEX: seed.toString("hex"),
        },
      },
    );
    if (cargo.status !== 0) {
      process.exitCode = cargo.status ?? 1;
    }
  } finally {
    await mf.dispose();
  }
}

await main();
