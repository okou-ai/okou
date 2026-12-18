import assert from "node:assert/strict";
import { execFile } from "node:child_process";
import { createHash } from "node:crypto";
import { once } from "node:events";
import { mkdtemp, rm, writeFile } from "node:fs/promises";
import { createServer } from "node:http";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { test } from "node:test";

const execFileAsync = promisify(execFile);
const publisher = fileURLToPath(
  new URL("../release/publish-okou-node-r2.sh", import.meta.url),
);

const BINARIES = [
  "okou-node-linux-x86_64",
  "okou-node-linux-aarch64",
  "okou-node-darwin-arm64",
  "okou-node-darwin-x86_64",
];
const MANIFEST_KEY = "node-updates/okou/manifest.json";
const INSTALLER_KEY = "node-updates/okou/install.sh";
const PUBLICATION_SHA = "b".repeat(40);

function sha256Hex(buffer) {
  return createHash("sha256").update(buffer).digest("hex");
}

function etag(buffer) {
  return `"${sha256Hex(buffer)}"`;
}

async function createAssetsDir(t, version, salt = "") {
  const dir = await mkdtemp(join(tmpdir(), "okou-node-assets-"));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const lines = [];
  for (const binary of BINARIES) {
    const content = Buffer.from(
      `#!/bin/sh\necho ${binary} ${version}${salt}\n`,
    );
    await writeFile(join(dir, binary), content, { mode: 0o755 });
    lines.push(`${sha256Hex(content)}  ${binary}`);
  }
  await writeFile(join(dir, "SHA256SUMS"), `${lines.join("\n")}\n`);
  await writeFile(
    join(dir, "provenance.sigstore.json"),
    JSON.stringify({
      version,
      mediaType: "application/vnd.dev.sigstore.bundle",
    }),
  );
  await writeFile(
    join(dir, "install.sh"),
    `#!/bin/sh\n# installer ${version}${salt}\n`,
    { mode: 0o755 },
  );
  return dir;
}

async function startMockR2AndCdn(t, { initialObjects = new Map(), mode } = {}) {
  const objects = new Map(initialObjects);
  let manifestReads = 0;

  const failXml = (res, status, code) => {
    res.writeHead(status, { "content-type": "application/xml" });
    res.end(`<Error><Code>${code}</Code><Message>fixture</Message></Error>`);
  };

  const s3Server = createServer(async (req, res) => {
    const url = new URL(req.url, "http://localhost");
    const prefix = "/node-test/";
    if (!url.pathname.startsWith(prefix)) {
      return failXml(res, 404, "NoSuchBucket");
    }
    const key = url.pathname.slice(prefix.length);
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = Buffer.concat(chunks);

    if (req.method === "GET") {
      const object = objects.get(key);
      if (!object) return failXml(res, 404, "NoSuchKey");
      res.writeHead(200, {
        etag: etag(object),
        "content-length": object.length,
        "content-type": "application/octet-stream",
      });
      if (
        mode === "manifest-race" &&
        key === MANIFEST_KEY &&
        manifestReads === 0
      ) {
        manifestReads += 1;
        objects.set(
          MANIFEST_KEY,
          Buffer.from(
            JSON.stringify({
              schemaVersion: 1,
              version: "1.30.0",
              pubDate: "2026-12-18T00:00:00.000Z",
            }) + "\n",
          ),
        );
      }
      return res.end(object);
    }

    if (req.method !== "PUT") {
      return failXml(res, 405, "MethodNotAllowed");
    }

    const previous = objects.get(key);
    if (
      (req.headers["if-none-match"] === "*" && previous) ||
      (req.headers["if-match"] &&
        req.headers["if-match"] !== (previous && etag(previous)))
    ) {
      return failXml(res, 412, "PreconditionFailed");
    }
    objects.set(key, body);
    res.writeHead(200, { etag: etag(body) });
    res.end();
  });

  const cdnServer = createServer((req, res) => {
    const key = new URL(req.url, "http://localhost").pathname.replace(
      /^\/+/,
      "",
    );
    const object = objects.get(key);
    if (!object) {
      res.writeHead(404);
      res.end();
      return;
    }
    res.writeHead(200, { "content-length": object.length });
    res.end(object);
  });

  s3Server.listen(0, "127.0.0.1");
  cdnServer.listen(0, "127.0.0.1");
  await Promise.all([
    once(s3Server, "listening"),
    once(cdnServer, "listening"),
  ]);

  t.after(async () => {
    s3Server.closeAllConnections();
    cdnServer.closeAllConnections();
    await Promise.all([
      new Promise((resolve) => s3Server.close(resolve)),
      new Promise((resolve) => cdnServer.close(resolve)),
    ]);
  });

  return {
    endpoint: `http://127.0.0.1:${s3Server.address().port}`,
    cdnBaseUrl: `http://127.0.0.1:${cdnServer.address().port}`,
    objects,
  };
}

async function runPublish(t, r2, assetsDir, version, extraEnv = {}) {
  const workDir = await mkdtemp(join(tmpdir(), "okou-node-r2-env-"));
  t.after(() => rm(workDir, { recursive: true, force: true }));
  const config = join(workDir, "aws-config");
  await writeFile(config, "");
  return execFileAsync(
    "bash",
    [
      publisher,
      r2.endpoint,
      "node-test",
      r2.cdnBaseUrl,
      assetsDir,
      PUBLICATION_SHA,
      version,
    ],
    {
      signal: t.signal,
      env: {
        PATH: process.env.PATH,
        TMPDIR: workDir,
        AWS_ACCESS_KEY_ID: "test-access-key",
        AWS_SECRET_ACCESS_KEY: "test-secret-key",
        AWS_DEFAULT_REGION: "auto",
        AWS_EC2_METADATA_DISABLED: "true",
        AWS_CONFIG_FILE: config,
        AWS_SHARED_CREDENTIALS_FILE: config,
        ...extraEnv,
      },
    },
  );
}

test("bootstraps R2 manifest, upgrades atomically, and retries same version idempotently", async (t) => {
  const r2 = await startMockR2AndCdn(t);
  const assets128 = await createAssetsDir(t, "1.28.0");

  await runPublish(t, r2, assets128, "1.28.0", {
    OKOU_NODE_PUB_DATE: "2026-12-18T00:00:00.000Z",
  });

  const manifest128 = JSON.parse(r2.objects.get(MANIFEST_KEY).toString("utf8"));
  assert.deepEqual(manifest128, {
    schemaVersion: 1,
    version: "1.28.0",
    pubDate: "2026-12-18T00:00:00.000Z",
  });
  assert.ok(
    r2.objects.has("node-updates/okou/releases/v1.28.0/okou-node-linux-x86_64"),
  );
  assert.ok(r2.objects.has("node-updates/okou/releases/v1.28.0/SHA256SUMS"));
  assert.ok(
    r2.objects.has(
      "node-updates/okou/releases/v1.28.0/provenance.sigstore.json",
    ),
  );
  assert.ok(r2.objects.has(INSTALLER_KEY));

  // Re-publishing identical 1.28.0 succeeds and preserves pubDate.
  await runPublish(t, r2, assets128, "1.28.0");
  const manifestRetry = JSON.parse(
    r2.objects.get(MANIFEST_KEY).toString("utf8"),
  );
  assert.deepEqual(manifestRetry, manifest128);

  // Publishing 1.29.0 advances manifest atomically.
  const assets129 = await createAssetsDir(t, "1.29.0");
  await runPublish(t, r2, assets129, "1.29.0");
  const manifest129 = JSON.parse(r2.objects.get(MANIFEST_KEY).toString("utf8"));
  assert.equal(manifest129.version, "1.29.0");
  assert.match(
    r2.objects.get(INSTALLER_KEY).toString("utf8"),
    /# installer 1\.29\.0/,
  );

  // Downgrading back to 1.28.0 fails closed without overwriting manifest.
  await assert.rejects(
    runPublish(t, r2, assets128, "1.28.0"),
    /Refusing to downgrade okou-node manifest from 1\.29\.0 to 1\.28\.0/,
  );
  assert.equal(
    JSON.parse(r2.objects.get(MANIFEST_KEY).toString("utf8")).version,
    "1.29.0",
  );
});

test("fails closed when an existing immutable release asset has different bytes", async (t) => {
  const initialObjects = new Map([
    [
      "node-updates/okou/releases/v1.28.0/okou-node-linux-x86_64",
      Buffer.from("different-bytes"),
    ],
  ]);
  const r2 = await startMockR2AndCdn(t, { initialObjects });
  const assets128 = await createAssetsDir(t, "1.28.0");

  await assert.rejects(
    runPublish(t, r2, assets128, "1.28.0"),
    /Immutable release asset upload failed/,
  );
  assert.equal(r2.objects.has(MANIFEST_KEY), false);
});

test("fails closed on concurrent manifest update race", async (t) => {
  const initialObjects = new Map([
    [
      MANIFEST_KEY,
      Buffer.from(
        JSON.stringify({
          schemaVersion: 1,
          version: "1.28.0",
          pubDate: "2026-12-18T00:00:00.000Z",
        }) + "\n",
      ),
    ],
  ]);
  const r2 = await startMockR2AndCdn(t, {
    initialObjects,
    mode: "manifest-race",
  });
  const assets129 = await createAssetsDir(t, "1.29.0");

  await assert.rejects(
    runPublish(t, r2, assets129, "1.29.0"),
    /okou-node manifest R2 publication could not be verified/,
  );
  assert.equal(
    JSON.parse(r2.objects.get(MANIFEST_KEY).toString("utf8")).version,
    "1.30.0",
  );
});
