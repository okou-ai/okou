import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import fsp from "node:fs/promises";
import http from "node:http";
import os from "node:os";
import path from "node:path";
import { createRequire } from "node:module";
import { Readable } from "node:stream";
import test from "node:test";
import zlib from "node:zlib";

const require = createRequire(import.meta.url);
const REPO_ROOT = path.resolve(path.dirname(new URL(import.meta.url).pathname), "../../..");
const ACTION_DIR = path.join(REPO_ROOT, ".github/actions/r2-rust-cache");

const {
  createArchive,
  extractArchive,
  replaceDirectoryAtomically,
  resolveCompression,
  validateTarStream,
} = require(path.join(ACTION_DIR, "lib/archive.js"));
const {
  STATE_KEY,
  runRestore,
  runSave,
  validateManifest,
} = require(path.join(ACTION_DIR, "lib/cache.js"));
const {
  ONE_WEEK_MS,
  cleanGit,
  cleanRegistry,
  cleanTargetDir,
} = require(path.join(ACTION_DIR, "lib/cleanup.js"));
const {
  buildPrefix,
  computeEnvHash,
  computeLockHash,
  extractExternalCargoLockStanzas,
  getExternalPackages,
  parseWorkspace,
  validateR2Config,
  validateSharedKey,
} = require(path.join(ACTION_DIR, "lib/config.js"));
const { R2Client, encodeS3Path, signS3Request } = require(path.join(ACTION_DIR, "lib/r2.js"));

const TEST_ACCESS_KEY = "fixture-r2-access-key";
const TEST_SECRET_KEY = "fixture-r2-secret-key";
const TEST_ACCOUNT_ID = "fixture-r2-account";
const TEST_BUCKET = "fixture-ci-cache-bucket";
const TEST_REPO = "okou-ai/okou";
const TEST_COMMIT = "1234567890abcdef1234567890abcdef12345678";

function createTarHeader({ name, mode = 0o644, size = 0, typeflag = "0", linkname = "", prefix = "" }) {
  const block = Buffer.alloc(512, 0);
  block.write(name, 0, 100, "utf8");
  block.write(`${mode.toString(8).padStart(7, "0")}\0`, 100, 8, "ascii");
  block.write("0000000\0", 108, 8, "ascii");
  block.write("0000000\0", 116, 8, "ascii");
  block.write(`${size.toString(8).padStart(11, "0")}\0`, 124, 12, "ascii");
  block.write("00000000000\0", 136, 12, "ascii");
  block.fill(0x20, 148, 156);
  block[156] = typeflag.charCodeAt(0);
  block.write(linkname, 157, 100, "utf8");
  block.write("ustar\0", 257, 6, "ascii");
  block.write("00", 263, 2, "ascii");
  block.write(prefix, 345, 155, "utf8");

  let checksum = 0;
  for (let i = 0; i < 512; i += 1) {
    checksum += block[i];
  }
  block.write(`${checksum.toString(8).padStart(6, "0")}\0 `, 148, 8, "ascii");
  return block;
}

function buildSyntheticTar(entries) {
  const parts = [];
  for (const entry of entries) {
    const content = entry.content ? Buffer.from(entry.content) : Buffer.alloc(0);
    parts.push(
      createTarHeader({
        name: entry.name,
        mode: entry.mode ?? (entry.typeflag === "5" ? 0o755 : 0o644),
        size: content.length,
        typeflag: entry.typeflag ?? "0",
        linkname: entry.linkname ?? "",
        prefix: entry.prefix ?? "",
      }),
    );
    if (content.length > 0) {
      parts.push(content);
      const pad = (512 - (content.length % 512)) % 512;
      if (pad > 0) {
        parts.push(Buffer.alloc(pad, 0));
      }
    }
  }
  parts.push(Buffer.alloc(1024, 0));
  return Buffer.concat(parts);
}

function buildPaxRecord(key, value) {
  const body = `${key}=${value}\n`;
  let len = Buffer.byteLength(body) + 2;
  while (true) {
    const candidate = `${len} ${body}`;
    const actual = Buffer.byteLength(candidate);
    if (actual === len) {
      return Buffer.from(candidate, "utf8");
    }
    len = actual;
  }
}

function createMemoryLogger() {
  const info = [];
  const warnings = [];
  const masked = [];
  return {
    infoLog: info,
    warningLog: warnings,
    maskedLog: masked,
    addMask(secret) {
      if (secret) masked.push(secret);
    },
    info(msg) {
      info.push(msg);
    },
    warning(msg) {
      warnings.push(msg);
    },
    startGroup() {},
    endGroup() {},
  };
}

function parseGitHubFileCommands(filePath) {
  const out = {};
  if (!fs.existsSync(filePath)) {
    return out;
  }
  const lines = fs.readFileSync(filePath, "utf8").split("\n");
  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i];
    if (!line) continue;
    const heredoc = line.match(/^([^=]+)<<(.+)$/);
    if (heredoc) {
      const [, key, delim] = heredoc;
      const body = [];
      i += 1;
      while (i < lines.length && lines[i] !== delim) {
        body.push(lines[i]);
        i += 1;
      }
      out[key] = body.join("\n");
    } else {
      const eq = line.indexOf("=");
      if (eq !== -1) {
        out[line.slice(0, eq)] = line.slice(eq + 1);
      }
    }
  }
  return out;
}

async function startMockR2Server() {
  const objects = new Map();
  const requests = [];
  let hooks = {};

  const server = http.createServer((req, res) => {
    const chunks = [];
    req.on("data", (chunk) => chunks.push(chunk));
    req.on("end", () => {
      const body = Buffer.concat(chunks);
      const urlPath = decodeURIComponent(new URL(req.url, "http://127.0.0.1").pathname);
      const prefix = `/${TEST_BUCKET}/`;
      const key = urlPath.startsWith(prefix) ? urlPath.slice(prefix.length) : urlPath;

      const record = {
        method: req.method,
        key,
        headers: { ...req.headers },
        bodyLength: body.length,
      };
      requests.push(record);

      // Verify every request is SigV4-signed with our test access key.
      const auth = String(req.headers.authorization || "");
      if (!auth.startsWith(`AWS4-HMAC-SHA256 Credential=${TEST_ACCESS_KEY}/`)) {
        res.writeHead(403, { "content-type": "application/xml" });
        res.end("<Error><Code>AccessDenied</Code></Error>");
        return;
      }

      if (typeof hooks.onRequest === "function") {
        const handled = hooks.onRequest({ req, res, key, body, objects, record });
        if (handled) {
          return;
        }
      }

      if (req.method === "PUT") {
        const existing = objects.get(key);
        const ifNoneMatch = req.headers["if-none-match"];
        const ifMatch = req.headers["if-match"];
        if (ifNoneMatch === "*" && existing) {
          res.writeHead(412, { "content-type": "application/xml" });
          res.end("<Error><Code>PreconditionFailed</Code></Error>");
          return;
        }
        if (ifMatch && (!existing || existing.etag !== ifMatch)) {
          res.writeHead(412, { "content-type": "application/xml" });
          res.end("<Error><Code>PreconditionFailed</Code></Error>");
          return;
        }
        const etag = `"${crypto.createHash("md5").update(body).digest("hex")}"`;
        objects.set(key, {
          body,
          etag,
          contentType: req.headers["content-type"] || "application/octet-stream",
        });
        res.writeHead(200, { etag });
        res.end();
        return;
      }

      if (req.method === "HEAD") {
        const existing = objects.get(key);
        if (!existing) {
          res.writeHead(404);
          res.end();
          return;
        }
        res.writeHead(200, {
          "content-length": String(existing.body.length),
          etag: existing.etag,
          "content-type": existing.contentType,
        });
        res.end();
        return;
      }

      if (req.method === "GET") {
        const existing = objects.get(key);
        if (!existing) {
          res.writeHead(404, { "content-type": "application/xml" });
          res.end("<Error><Code>NoSuchKey</Code></Error>");
          return;
        }
        const range = req.headers.range;
        if (range) {
          const match = String(range).match(/^bytes=(\d+)-(\d+)$/);
          if (match) {
            const start = Number.parseInt(match[1], 10);
            const end = Math.min(Number.parseInt(match[2], 10), existing.body.length - 1);
            const slice = existing.body.subarray(start, end + 1);
            res.writeHead(206, {
              "content-length": String(slice.length),
              "content-range": `bytes ${start}-${end}/${existing.body.length}`,
              etag: existing.etag,
              "content-type": existing.contentType,
            });
            res.end(slice);
            return;
          }
        }
        res.writeHead(200, {
          "content-length": String(existing.body.length),
          etag: existing.etag,
          "content-type": existing.contentType,
        });
        res.end(existing.body);
        return;
      }

      if (req.method === "DELETE") {
        objects.delete(key);
        res.writeHead(204);
        res.end();
        return;
      }

      res.writeHead(405);
      res.end();
    });
  });

  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const addr = server.address();
  return {
    endpointUrl: `http://127.0.0.1:${addr.port}`,
    objects,
    requests,
    setHooks(nextHooks) {
      hooks = nextHooks || {};
    },
    async close() {
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

function makeFakeExecFile({ workspaceRoot, cargoHome, externalPackages = [], failFullMetadata = false }) {
  return (cmd, args) => {
    if (cmd === "rustc" && args[0] === "-vV") {
      return [
        "rustc 1.100.1 (abcdef123 2026-12-01)",
        "binary: rustc",
        "commit-hash: abcdef1234567890abcdef1234567890abcdef12",
        "host: x86_64-unknown-linux-gnu",
        "release: 1.100.1",
      ].join("\n");
    }
    if (cmd === "cargo" && args[0] === "metadata") {
      if (args.includes("--no-deps")) {
        return JSON.stringify({
          packages: [
            {
              name: "okou-runner",
              edition: "2024",
              manifest_path: path.join(workspaceRoot, "runner", "Cargo.toml"),
              features: { default: [] },
              dependencies: [
                {
                  name: "serde",
                  source: "registry+https://github.com/rust-lang/crates.io-index",
                  req: "^1.0",
                  kind: null,
                  target: null,
                  uses_default_features: false,
                  features: ["derive"],
                  optional: false,
                  rename: null,
                },
              ],
            },
          ],
        });
      }
      if (failFullMetadata) {
        throw new Error("simulated cargo metadata failure");
      }
      return JSON.stringify({
        packages: [
          {
            name: "okou-runner",
            version: "1.0.0",
            manifest_path: path.join(workspaceRoot, "runner", "Cargo.toml"),
            targets: [{ name: "runner", kind: ["bin"] }],
          },
          ...externalPackages.map((pkg) => ({
            name: pkg.name,
            version: pkg.version,
            manifest_path:
              pkg.manifest_path ||
              path.join(cargoHome, "registry", "src", "index.crates.io-abc", `${pkg.name}-${pkg.version}`, "Cargo.toml"),
            targets: pkg.targets || [{ name: pkg.name.replace(/-/g, "_"), kind: ["lib"] }],
          })),
        ],
      });
    }
    throw new Error(`Unexpected command: ${cmd} ${args.join(" ")}`);
  };
}

async function setupWorkspaceFixture(rootDir, { lockChecksum = "aaaa", workspaceVersion = "1.0.0" } = {}) {
  const workspaceRoot = path.join(rootDir, "crates");
  const cargoHome = path.join(rootDir, "cargo-home");
  await fsp.mkdir(path.join(workspaceRoot, "runner"), { recursive: true });
  await fsp.mkdir(cargoHome, { recursive: true });
  await fsp.writeFile(
    path.join(workspaceRoot, "Cargo.toml"),
    '[workspace]\nmembers = ["runner"]\n[profile.release]\nlto = false\n',
  );
  await fsp.writeFile(
    path.join(workspaceRoot, "Cargo.lock"),
    [
      "version = 4",
      "",
      "[[package]]",
      'name = "okou-runner"',
      `version = "${workspaceVersion}"`,
      'dependencies = ["serde", "aws-lc-sys"]',
      "",
      "[[package]]",
      'name = "serde"',
      'version = "1.0.215"',
      'source = "registry+https://github.com/rust-lang/crates.io-index"',
      `checksum = "${lockChecksum}"`,
      "",
      "[[package]]",
      'name = "aws-lc-sys"',
      'version = "0.28.0"',
      'source = "registry+https://github.com/rust-lang/crates.io-index"',
      'checksum = "bbbb"',
      "",
    ].join("\n"),
  );
  return { workspaceRoot, cargoHome };
}

test("SigV4 signing produces deterministic headers and rejects non-loopback HTTP", async () => {
  const url = `https://${TEST_ACCOUNT_ID}.r2.cloudflarestorage.com${encodeS3Path(TEST_BUCKET, "rust-cache/v1/Linux-x64/check/0123456789abcdef/manifest.json")}`;
  const now = new Date("2026-12-14T05:00:00.000Z");
  const signedA = signS3Request({
    method: "GET",
    url,
    headers: { range: "bytes=0-65536" },
    accessKeyId: TEST_ACCESS_KEY,
    secretAccessKey: TEST_SECRET_KEY,
    now,
  });
  const signedB = signS3Request({
    method: "GET",
    url,
    headers: { range: "bytes=0-65536" },
    accessKeyId: TEST_ACCESS_KEY,
    secretAccessKey: TEST_SECRET_KEY,
    now,
  });
  assert.deepEqual(signedA, signedB);
  assert.equal(signedA.host, `${TEST_ACCOUNT_ID}.r2.cloudflarestorage.com`);
  assert.equal(signedA["x-amz-date"], "20261214T050000Z");
  assert.match(
    signedA.authorization,
    /^AWS4-HMAC-SHA256 Credential=fixture-r2-access-key\/20261214\/auto\/s3\/aws4_request, SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, Signature=[0-9a-f]{64}$/,
  );

  const client = new R2Client({
    endpointUrl: "http://example.com",
    bucketName: TEST_BUCKET,
    accessKeyId: TEST_ACCESS_KEY,
    secretAccessKey: TEST_SECRET_KEY,
  });
  await assert.rejects(() => client.headObject("test"), /Unsupported R2 endpoint protocol/);
});

test("config validation, workspace parsing, and lock/env hash stability", async () => {
  const tmp = await fsp.mkdtemp(path.join(os.tmpdir(), "r2-rust-cache-cfg-"));
  try {
    const ws1 = parseWorkspace("crates -> target", tmp);
    assert.equal(ws1.root, path.join(tmp, "crates"));
    assert.equal(ws1.target, path.join(tmp, "crates", "target"));
    const ws2 = parseWorkspace("crates", tmp);
    assert.deepEqual(ws2, ws1);

    assert.throws(() => parseWorkspace("crates\nother", tmp), /exactly one workspace/);
    assert.throws(() => parseWorkspace("crates -> ../target", tmp), /must stay inside/);
    assert.throws(() => parseWorkspace("crates -> /tmp/target", tmp), /must be relative/);
    assert.throws(() => parseWorkspace("crates -> out", tmp), /basename must be 'target'/);

    assert.equal(validateSharedKey("x86_64-musl-release-abcdef"), "x86_64-musl-release-abcdef");
    assert.throws(() => validateSharedKey("../escape"));
    assert.throws(() => validateSharedKey("bad/key"));
    assert.throws(() => validateSharedKey(""));

    assert.equal(validateR2Config({ accessKeyId: "", secretAccessKey: "x", accountId: "a", bucketName: "bbb" }).configured, false);
    assert.equal(validateR2Config({ accessKeyId: "k", secretAccessKey: "s", accountId: "bad/id", bucketName: "bbb" }).configured, false);
    assert.equal(validateR2Config({ accessKeyId: "k", secretAccessKey: "s", accountId: "acct", bucketName: "UPPER" }).configured, false);

    // Workspace version bump in Cargo.lock must keep lockHash stable; external checksum bump must rotate it.
    const fixA = await setupWorkspaceFixture(path.join(tmp, "a"), { workspaceVersion: "1.0.0", lockChecksum: "aaaa" });
    const fixB = await setupWorkspaceFixture(path.join(tmp, "b"), { workspaceVersion: "2.5.9", lockChecksum: "aaaa" });
    const fixC = await setupWorkspaceFixture(path.join(tmp, "c"), { workspaceVersion: "1.0.0", lockChecksum: "cccc" });

    const lockA = computeLockHash({
      cwd: path.join(tmp, "a"),
      workspaceRoot: fixA.workspaceRoot,
      execFile: makeFakeExecFile({ workspaceRoot: fixA.workspaceRoot, cargoHome: fixA.cargoHome }),
    });
    const lockB = computeLockHash({
      cwd: path.join(tmp, "b"),
      workspaceRoot: fixB.workspaceRoot,
      execFile: makeFakeExecFile({ workspaceRoot: fixB.workspaceRoot, cargoHome: fixB.cargoHome }),
    });
    const lockC = computeLockHash({
      cwd: path.join(tmp, "c"),
      workspaceRoot: fixC.workspaceRoot,
      execFile: makeFakeExecFile({ workspaceRoot: fixC.workspaceRoot, cargoHome: fixC.cargoHome }),
    });
    assert.equal(lockA.lockHash, lockB.lockHash);
    assert.notEqual(lockA.lockHash, lockC.lockHash);

    // Editing Cargo.toml profile must rotate lockHash.
    await fsp.appendFile(path.join(fixA.workspaceRoot, "Cargo.toml"), "codegen-units = 1\n");
    const lockProfileChanged = computeLockHash({
      cwd: path.join(tmp, "a"),
      workspaceRoot: fixA.workspaceRoot,
      execFile: makeFakeExecFile({ workspaceRoot: fixA.workspaceRoot, cargoHome: fixA.cargoHome }),
    });
    assert.notEqual(lockProfileChanged.lockHash, lockB.lockHash);

    // Non-v3/v4 Cargo.lock falls back to hashing raw lockfile content.
    const v1 = extractExternalCargoLockStanzas("[[package]]\nname = \"x\"\n");
    assert.equal(v1.parsed, false);

    // computeEnvHash includes CARGO/RUST prefixes and ignores unrelated & path/log/rustup env vars.
    const execFile = makeFakeExecFile({ workspaceRoot: fixB.workspaceRoot, cargoHome: fixB.cargoHome });
    const env1 = computeEnvHash({
      env: {
        RUSTC_WRAPPER: "sccache",
        CARGO_HOME: "/usr/local/cargo",
        RUSTUP_HOME: "/usr/local/rustup",
        RUSTUP_TOOLCHAIN: "1.100.1-x86_64-unknown-linux-gnu",
        RUST_BACKTRACE: "1",
        RUST_LOG: "debug",
        UNRELATED: "1",
      },
      execFile,
    });
    const env2 = computeEnvHash({
      env: {
        RUSTC_WRAPPER: "sccache",
        CARGO_HOME: "/home/runner/.cargo",
        RUSTUP_HOME: "/home/runner/.rustup",
        RUST_BACKTRACE: "full",
        RUST_LOG: "info",
        UNRELATED: "2",
      },
      execFile,
    });
    const env3 = computeEnvHash({ env: { RUSTC_WRAPPER: "", UNRELATED: "1" }, execFile });
    assert.equal(env1.envHash, env2.envHash);
    assert.notEqual(env1.envHash, env3.envHash);

    // getExternalPackages handles symlinked workspaceRoot and workspace_members IDs accurately.
    const symlinkedRoot = path.join(tmp, "crates-symlink");
    await fsp.symlink(fixA.workspaceRoot, symlinkedRoot);
    const canonicalFixARoot = fs.realpathSync(fixA.workspaceRoot);
    const extRes = getExternalPackages({
      workspaceRoot: symlinkedRoot,
      execFile: () =>
        JSON.stringify({
          workspace_members: ["path+file:///external-ws-member#0.1.0"],
          packages: [
            {
              id: "path+file:///workspace-canonical#1.0.0",
              name: "okou-runner",
              version: "1.0.0",
              manifest_path: path.join(canonicalFixARoot, "runner", "Cargo.toml"),
              targets: [{ name: "okou_runner", kind: ["lib"] }],
            },
            {
              id: "path+file:///external-ws-member#0.1.0",
              name: "okou-ws-member",
              version: "0.1.0",
              manifest_path: path.join(tmp, "outside-member", "Cargo.toml"),
              targets: [{ name: "okou_ws_member", kind: ["lib"] }],
            },
            {
              id: "registry+https://github.com/rust-lang/crates.io-index#serde@1.0.215",
              name: "serde",
              version: "1.0.215",
              manifest_path: path.join(fixA.cargoHome, "registry", "src", "index.crates.io-abc", "serde-1.0.215", "Cargo.toml"),
              targets: [{ name: "serde", kind: ["lib"] }],
            },
          ],
        }),
    });
    assert.equal(extRes.ok, true);
    assert.deepEqual(
      extRes.packages.map((p) => p.name),
      ["serde"],
    );
  } finally {
    await fsp.rm(tmp, { recursive: true, force: true });
  }
});

test("cleanup parity covers Cargo v1/v2, multi-profile targets, trybuild, registry, -sys src, git, and credentials", async () => {
  const tmp = await fsp.mkdtemp(path.join(os.tmpdir(), "r2-rust-cache-clean-"));
  try {
    const cargoHome = path.join(tmp, "cargo");
    const targetDir = path.join(tmp, "crates", "target");

    const touch = async (rel, content = "x", mtimeMs = null) => {
      const full = path.join(tmp, rel);
      await fsp.mkdir(path.dirname(full), { recursive: true });
      await fsp.writeFile(full, content);
      if (mtimeMs !== null) {
        const sec = mtimeMs / 1000;
        await fsp.utimes(full, sec, sec);
      }
      return full;
    };

    // Target layouts: debug (v1 + v2), cross triple release, llvm-cov-target/debug, tests/trybuild.
    await touch("crates/target/CACHEDIR.TAG", "tag");
    await touch("crates/target/stray.txt", "rm");
    await touch("crates/target/debug/okou-runner", "bin");
    await touch("crates/target/debug/incremental/foo/bar", "inc");
    await touch("crates/target/debug/deps/libserde-1234.rlib", "keep");
    await touch("crates/target/debug/deps/libmy_dep-9999.rlib", "keep-hyphen");
    await touch("crates/target/debug/deps/libokou_runner-abcd.rlib", "rm-ws");
    await touch("crates/target/debug/build/aws-lc-sys-deadbeef/out/lib.a", "keep-v1");
    await touch("crates/target/debug/build/aws-lc-sys/out/lib.a", "keep-v2");
    await touch("crates/target/debug/build/okou-runner-1111/out/gen.rs", "rm-ws");
    await touch("crates/target/debug/.fingerprint/serde-1234/dep-lib", "keep");
    await touch("crates/target/debug/.fingerprint/okou-runner-1111/dep-bin", "rm-ws");

    await touch("crates/target/x86_64-unknown-linux-musl/release/runner", "bin");
    await touch("crates/target/x86_64-unknown-linux-musl/release/deps/libserde-aaaa.rlib", "keep");
    await touch("crates/target/x86_64-unknown-linux-musl/release/deps/libokou_runner-bbbb.rlib", "rm");

    await touch("crates/target/llvm-cov-target/debug/deps/libserde-cccc.rlib", "keep");
    await touch("crates/target/llvm-cov-target/debug/deps/libokou_runner-dddd.rlib", "rm");

    await touch("crates/target/tests/trybuild/debug/deps/libserde-eeee.rlib", "keep");
    await touch("crates/target/tests/trybuild/debug/deps/libokou_runner-ffff.rlib", "rm");
    await touch("crates/target/tests/stray-dir/file", "rm");

    // Registry & credentials & git.
    await touch("cargo/credentials.toml", "secret-token");
    await touch("cargo/credentials", "legacy-token");
    await touch("cargo/registry/cache/index.crates.io-abc/serde-1.0.215.crate", "keep");
    await touch("cargo/registry/cache/index.crates.io-abc/unused-0.1.0.crate", "rm");
    await touch("cargo/registry/src/index.crates.io-abc/aws-lc-sys-0.28.0/build.rs", "keep-sys");
    await touch("cargo/registry/src/index.crates.io-abc/serde-1.0.215/src/lib.rs", "rm-non-sys");
    await touch("cargo/registry/index/index.crates.io-abc/.cache/se/rd/serde", "keep-sparse");
    await touch("cargo/registry/index/index.crates.io-abc/.cache/in/fl/inflector", "keep-mixed-case-sparse");
    await touch("cargo/registry/index/index.crates.io-abc/.cache/un/us/unused", "rm-sparse");

    const cargoHomeLink = path.join(tmp, "cargo-link");
    await fsp.symlink(cargoHome, cargoHomeLink);
    const activeGitCheckout = path.join(fs.realpathSync(cargoHome), "git", "checkouts", "repo-a-111", "ref1");
    await touch("cargo/git/checkouts/repo-a-111/ref1/Cargo.toml", "keep");
    await touch("cargo/git/checkouts/repo-a-111/oldref/Cargo.toml", "rm");
    await touch("cargo/git/checkouts/repo-unused-222/ref2/Cargo.toml", "rm");
    await touch("cargo/git/db/repo-a-111/HEAD", "keep");
    await touch("cargo/git/db/repo-unused-222/HEAD", "rm");

    const packages = [
      { name: "serde", version: "1.0.215", targets: ["serde"] },
      { name: "Inflector", version: "0.11.4", targets: ["inflector"] },
      { name: "my-dep", version: "0.2.0", targets: ["my-dep"] },
      { name: "aws-lc-sys", version: "0.28.0", targets: ["aws_lc_sys"] },
      { name: "git-dep", version: "0.1.0", path: activeGitCheckout, targets: ["git_dep"] },
    ];

    await cleanTargetDir(targetDir, packages);
    await cleanRegistry(cargoHome, packages);
    await cleanGit(cargoHomeLink, packages);

    const exists = (rel) => fs.existsSync(path.join(tmp, rel));
    assert.equal(exists("crates/target/CACHEDIR.TAG"), true);
    assert.equal(exists("crates/target/stray.txt"), false);
    assert.equal(exists("crates/target/debug/okou-runner"), false);
    assert.equal(exists("crates/target/debug/incremental"), false);
    assert.equal(exists("crates/target/debug/deps/libserde-1234.rlib"), true);
    assert.equal(exists("crates/target/debug/deps/libmy_dep-9999.rlib"), true);
    assert.equal(exists("crates/target/debug/deps/libokou_runner-abcd.rlib"), false);
    assert.equal(exists("crates/target/debug/build/aws-lc-sys-deadbeef/out/lib.a"), true);
    assert.equal(exists("crates/target/debug/build/aws-lc-sys/out/lib.a"), true);
    assert.equal(exists("crates/target/debug/build/okou-runner-1111"), false);
    assert.equal(exists("crates/target/debug/.fingerprint/serde-1234/dep-lib"), true);
    assert.equal(exists("crates/target/debug/.fingerprint/okou-runner-1111"), false);
    assert.equal(exists("crates/target/x86_64-unknown-linux-musl/release/runner"), false);
    assert.equal(exists("crates/target/x86_64-unknown-linux-musl/release/deps/libserde-aaaa.rlib"), true);
    assert.equal(exists("crates/target/x86_64-unknown-linux-musl/release/deps/libokou_runner-bbbb.rlib"), false);
    assert.equal(exists("crates/target/llvm-cov-target/debug/deps/libserde-cccc.rlib"), true);
    assert.equal(exists("crates/target/llvm-cov-target/debug/deps/libokou_runner-dddd.rlib"), false);
    assert.equal(exists("crates/target/tests/trybuild/debug/deps/libserde-eeee.rlib"), true);
    assert.equal(exists("crates/target/tests/trybuild/debug/deps/libokou_runner-ffff.rlib"), false);
    assert.equal(exists("crates/target/tests/stray-dir"), false);

    assert.equal(exists("cargo/credentials.toml"), false);
    assert.equal(exists("cargo/credentials"), false);
    assert.equal(exists("cargo/registry/cache/index.crates.io-abc/serde-1.0.215.crate"), true);
    assert.equal(exists("cargo/registry/cache/index.crates.io-abc/unused-0.1.0.crate"), false);
    assert.equal(exists("cargo/registry/src/index.crates.io-abc/aws-lc-sys-0.28.0/build.rs"), true);
    assert.equal(exists("cargo/registry/src/index.crates.io-abc/serde-1.0.215"), false);
    assert.equal(exists("cargo/registry/index/index.crates.io-abc/.cache/se/rd/serde"), true);
    assert.equal(exists("cargo/registry/index/index.crates.io-abc/.cache/in/fl/inflector"), true);
    assert.equal(exists("cargo/registry/index/index.crates.io-abc/.cache/un/us/unused"), false);
    assert.equal(exists("cargo/git/checkouts/repo-a-111/ref1/Cargo.toml"), true);
    assert.equal(exists("cargo/git/checkouts/repo-a-111/oldref"), false);
    assert.equal(exists("cargo/git/checkouts/repo-unused-222"), false);
    assert.equal(exists("cargo/git/db/repo-a-111/HEAD"), true);
    assert.equal(exists("cargo/git/db/repo-unused-222"), false);

    // Timestamp-based fallback cleanup removes >7-day-old artifacts and retains fresh ones,
    // including fresh trybuild artifacts inside an old tests/trybuild parent directory.
    const nowMs = Date.now();
    const oldMs = nowMs - ONE_WEEK_MS - 60_000;
    const freshMs = nowMs - 10_000;
    await touch("crates/target/debug/deps/libstale-0001.rlib", "old", oldMs);
    await touch("crates/target/debug/deps/libfresh-0002.rlib", "new", freshMs);
    await touch("crates/target/tests/trybuild/debug/deps/libfresh_tb-0003.rlib", "new-tb", freshMs);
    await touch("crates/target/tests/trybuild/debug/deps/libstale_tb-0004.rlib", "old-tb", oldMs);
    await touch("crates/target/tests/fresh-stray.txt", "rm-stray", freshMs);
    await fsp.utimes(path.join(tmp, "crates/target/tests/trybuild"), oldMs / 1000, oldMs / 1000);
    await cleanTargetDir(targetDir, [], { checkTimestamp: true, nowMs });
    assert.equal(exists("crates/target/debug/deps/libstale-0001.rlib"), false);
    assert.equal(exists("crates/target/debug/deps/libfresh-0002.rlib"), true);
    assert.equal(exists("crates/target/tests/trybuild/debug/deps/libfresh_tb-0003.rlib"), true);
    assert.equal(exists("crates/target/tests/trybuild/debug/deps/libstale_tb-0004.rlib"), false);
    assert.equal(exists("crates/target/tests/fresh-stray.txt"), false);
  } finally {
    await fsp.rm(tmp, { recursive: true, force: true });
  }
});

test("tar stream validation rejects traversal, unsafe links, special nodes, setuid, and allows safe relative links & long paths", async () => {
  const rejectCases = [
    ["absolute path", [{ name: "/etc/passwd", content: "x" }]],
    ["dotdot traversal", [{ name: "target/../../escape", content: "x" }]],
    ["disallowed root", [{ name: "other/file", content: "x" }]],
    ["non-directory root file", [{ name: "target", typeflag: "0", content: "not-a-dir" }]],
    ["non-directory root self-symlink", [{ name: "target", typeflag: "2", linkname: "target" }]],
    ["absolute symlink", [{ name: "target/s", typeflag: "2", linkname: "/etc/passwd" }]],
    ["escaping relative symlink", [{ name: "target/a/s", typeflag: "2", linkname: "../../outside" }]],
    ["nested dotdot symlink lexical-collapse", [{ name: "target/a/s", typeflag: "2", linkname: "sub/../../outside" }]],
    ["cross-root symlink", [{ name: "target/s", typeflag: "2", linkname: "../registry/x" }]],
    [
      "chained symlink traversal",
      [
        { name: "target/a/s1", typeflag: "2", linkname: ".." },
        { name: "target/a/s1/file", content: "escape" },
      ],
    ],
    ["hardlink escape", [{ name: "target/h", typeflag: "1", linkname: "../escape" }]],
    ["hardlink targeting root directory", [{ name: "target/h", typeflag: "1", linkname: "target" }]],
    [
      "hardlink reparenting deep relative symlink",
      [
        { name: "target/a/b/c/sym", typeflag: "2", linkname: "../../../ok" },
        { name: "target/escape", typeflag: "1", linkname: "target/a/b/c/sym" },
      ],
    ],
    ["cross-root hardlink", [{ name: "target/h", typeflag: "1", linkname: "registry/file" }]],
    ["directory with non-zero size", [{ name: "target/dir/", typeflag: "5", content: "x" }]],
    ["symlink with non-zero size", [{ name: "target/s", typeflag: "2", linkname: "ok", content: "x" }]],
    ["hardlink with non-zero size", [{ name: "target/h", typeflag: "1", linkname: "target/ok", content: "x" }]],
    [
      "duplicate consecutive PAX x headers smuggling path",
      [
        { name: "PaxHeader1", typeflag: "x", content: buildPaxRecord("path", "/etc/passwd") },
        { name: "PaxHeader2", typeflag: "x", content: buildPaxRecord("mtime", "1700000000") },
        { name: "target/safe", content: "x" },
      ],
    ],
    [
      "mixed PAX x and GNU L headers",
      [
        { name: "PaxHeader", typeflag: "x", content: buildPaxRecord("mtime", "1700000000") },
        { name: "././@LongLink", typeflag: "L", content: "target/long\0" },
        { name: "target/safe", content: "x" },
      ],
    ],
    [
      "PAX global header overriding path",
      [
        { name: "GlobalPax", typeflag: "g", content: buildPaxRecord("path", "target/a") },
        { name: "target/b", content: "x" },
      ],
    ],
    [
      "malformed PAX size",
      [
        { name: "PaxHeader", typeflag: "x", content: buildPaxRecord("size", "not-a-number") },
        { name: "target/file", content: "x" },
      ],
    ],
    [
      "duplicate path key inside single PAX header",
      [
        {
          name: "PaxHeader",
          typeflag: "x",
          content: Buffer.concat([buildPaxRecord("path", "/etc/passwd"), buildPaxRecord("path", "target/ok")]),
        },
        { name: "target/ok", content: "x" },
      ],
    ],
    ["setuid bit", [{ name: "target/bin", mode: 0o4755, content: "x" }]],
    ["setgid bit", [{ name: "target/bin", mode: 0o2755, content: "x" }]],
    ["FIFO entry", [{ name: "target/pipe", typeflag: "6" }]],
    ["char device", [{ name: "target/dev", typeflag: "3" }]],
  ];

  for (const [label, entries] of rejectCases) {
    const tarBuf = buildSyntheticTar(entries);
    await assert.rejects(() => validateTarStream(Readable.from([tarBuf])), `expected rejection for ${label}`);
  }

  // Raw tar parser-differential rejections: bad checksum, trailing entry after EOF zero block,
  // negative base-256 size, and old-gnu ("ustar ") non-prefix header smuggling an outside name.
  const badChecksumBlock = createTarHeader({ name: "target/ok", content: "" });
  badChecksumBlock[0] = "X".charCodeAt(0);
  await assert.rejects(
    () => validateTarStream(Readable.from([Buffer.concat([badChecksumBlock, Buffer.alloc(1024, 0)])])),
    /checksum mismatch/,
  );

  const trailingAfterZero = Buffer.concat([
    createTarHeader({ name: "target/", typeflag: "5" }),
    Buffer.alloc(512, 0),
    createTarHeader({ name: "target/smuggled", typeflag: "2", linkname: "/etc/passwd" }),
    Buffer.alloc(1024, 0),
  ]);
  await assert.rejects(() => validateTarStream(Readable.from([trailingAfterZero])), /after end-of-archive zero block/);

  const negBase256 = createTarHeader({ name: "target/neg", size: 0 });
  negBase256.fill(0xff, 124, 136);
  negBase256.fill(0x20, 148, 156);
  let negSum = 0;
  for (let i = 0; i < 512; i += 1) negSum += negBase256[i];
  negBase256.write(`${negSum.toString(8).padStart(6, "0")}\0 `, 148, 8, "ascii");
  await assert.rejects(
    () => validateTarStream(Readable.from([Buffer.concat([negBase256, Buffer.alloc(1024, 0)])])),
    /base-256/,
  );

  const oldGnuSmuggle = createTarHeader({ name: "outside/evil", prefix: "target" });
  oldGnuSmuggle.write("ustar  \0", 257, 8, "ascii");
  oldGnuSmuggle.fill(0x20, 148, 156);
  let gnuSum = 0;
  for (let i = 0; i < 512; i += 1) gnuSum += oldGnuSmuggle[i];
  oldGnuSmuggle.write(`${gnuSum.toString(8).padStart(6, "0")}\0 `, 148, 8, "ascii");
  await assert.rejects(
    () => validateTarStream(Readable.from([Buffer.concat([oldGnuSmuggle, Buffer.alloc(1024, 0)])])),
    /escapes allowed cache roots/,
  );

  // PAX extended path & GNU long name (>100 chars) + safe relative symlink must pass.
  const longPath = `target/debug/deps/${"a".repeat(120)}.rlib`;
  const paxData = buildPaxRecord("path", longPath);
  const validTar = buildSyntheticTar([
    { name: "PaxHeader", typeflag: "x", content: paxData },
    { name: "truncated", content: "payload" },
    { name: "target/a/b/link", typeflag: "2", linkname: "../sibling" },
  ]);
  const res = await validateTarStream(Readable.from([validTar]));
  assert.equal(res.entryCount, 2);
  assert.deepEqual([...res.roots], ["target"]);

  // Real GNU tar round-trip with >120-char path and mock zstd codec binary.
  const tmp = await fsp.mkdtemp(path.join(os.tmpdir(), "r2-rust-cache-tar-"));
  try {
    const cargoHome = path.join(tmp, "cargo");
    const targetDir = path.join(tmp, "crates", "target");
    const longFile = path.join(targetDir, "debug", "deps", `${"long_crate_name_".repeat(8)}.rlib`);
    await fsp.mkdir(path.dirname(longFile), { recursive: true });
    await fsp.mkdir(path.join(cargoHome, "registry", "cache"), { recursive: true });
    await fsp.writeFile(longFile, "long-path-content");
    await fsp.writeFile(path.join(cargoHome, "registry", "cache", "ok.crate"), "crate-bytes");
    await fsp.symlink("../deps", path.join(targetDir, "debug", "deps-link"));

    // Create a mock zstd executable backed by Node gzip to test the zstd pipeline end-to-end.
    const binDir = path.join(tmp, "bin");
    await fsp.mkdir(binDir, { recursive: true });
    const fakeZstd = path.join(binDir, "zstd");
    await fsp.writeFile(
      fakeZstd,
      `#!${process.execPath}
const fs = require("node:fs");
const zlib = require("node:zlib");
const args = process.argv.slice(2);
const decompress = args.includes("-d");
if (decompress) {
  const file = args[args.length - 1];
  fs.createReadStream(file).pipe(zlib.createGunzip()).pipe(process.stdout);
} else {
  process.stdin.pipe(zlib.createGzip()).pipe(process.stdout);
}
`,
      { mode: 0o755 },
    );

    const comp = resolveCompression(`${binDir}${path.delimiter}${process.env.PATH || ""}`);
    assert.equal(comp.codec, "zstd");
    assert.equal(comp.ext, "zst");

    const archivePath = path.join(tmp, "out.tar.zst");
    const created = await createArchive({
      cargoHome,
      workspaceTarget: targetDir,
      outputPath: archivePath,
      compression: comp,
    });
    assert.equal(created.empty, false);
    assert.equal(created.codec, "zstd");

    const destCargo = path.join(tmp, "dest-cargo");
    const destTarget = path.join(tmp, "dest-crates", "target");
    await extractArchive({
      archivePath,
      codec: "zstd",
      cargoHome: destCargo,
      workspaceTarget: destTarget,
      envPath: `${binDir}${path.delimiter}${process.env.PATH || ""}`,
    });

    assert.equal(
      await fsp.readFile(path.join(destTarget, "debug", "deps", `${"long_crate_name_".repeat(8)}.rlib`), "utf8"),
      "long-path-content",
    );
    assert.equal(await fsp.readFile(path.join(destCargo, "registry", "cache", "ok.crate"), "utf8"), "crate-bytes");
    assert.equal(await fsp.readlink(path.join(destTarget, "debug", "deps-link")), "../deps");

    // Atomic replacement rolls back existing directory intact when rename fails.
    const rollbackDest = path.join(tmp, "rollback-dest");
    const rollbackStaged = path.join(tmp, "rollback-staged");
    await fsp.mkdir(rollbackDest, { recursive: true });
    await fsp.mkdir(rollbackStaged, { recursive: true });
    await fsp.writeFile(path.join(rollbackDest, "orig.txt"), "original");
    await fsp.writeFile(path.join(rollbackStaged, "new.txt"), "staged");
    await assert.rejects(
      () =>
        replaceDirectoryAtomically(rollbackStaged, rollbackDest, async (src, dst) => {
          if (src === rollbackStaged && dst === rollbackDest) {
            const err = new Error("EXDEV: cross-device link not permitted");
            err.code = "EXDEV";
            throw err;
          }
          return fsp.rename(src, dst);
        }),
      /EXDEV/,
    );
    assert.equal(await fsp.readFile(path.join(rollbackDest, "orig.txt"), "utf8"), "original");
    assert.equal((await fsp.readdir(tmp)).some((entry) => entry.includes(".r2-rust-cache-backup-")), false);

    // Same-st_dev bind-mount EXDEV fallback in extractArchive re-stages inside cargoHome without losing data.
    const exdevCargo = path.join(tmp, "exdev-cargo");
    const exdevTarget = path.join(tmp, "exdev-crates", "target");
    await fsp.mkdir(path.join(exdevCargo, "registry", "cache"), { recursive: true });
    await fsp.writeFile(path.join(exdevCargo, "registry", "cache", "stale.crate"), "old");
    let sawExdevFallback = false;
    await extractArchive({
      archivePath,
      codec: "zstd",
      cargoHome: exdevCargo,
      workspaceTarget: exdevTarget,
      envPath: `${binDir}${path.delimiter}${process.env.PATH || ""}`,
      renameFn: async (src, dst) => {
        if (src.startsWith(path.dirname(exdevTarget)) && dst.startsWith(exdevCargo)) {
          sawExdevFallback = true;
          const err = new Error("EXDEV: simulated bind-mount rename");
          err.code = "EXDEV";
          throw err;
        }
        return fsp.rename(src, dst);
      },
    });
    assert.equal(sawExdevFallback, true);
    assert.equal(await fsp.readFile(path.join(exdevCargo, "registry", "cache", "ok.crate"), "utf8"), "crate-bytes");
    assert.equal(fs.existsSync(path.join(exdevCargo, "registry", "cache", "stale.crate")), false);
    assert.equal((await fsp.readdir(exdevCargo)).some((entry) => entry.includes(".r2-rust-cache-")), false);
    assert.equal(
      await fsp.readFile(path.join(exdevTarget, "debug", "deps", `${"long_crate_name_".repeat(8)}.rlib`), "utf8"),
      "long-path-content",
    );

    // End-to-end PoC regression: a directory header with non-zero size hiding an escaping symlink
    // in the next 512-byte block must be rejected by extractArchive before GNU tar can extract it.
    const smuggledTar = Buffer.concat([
      createTarHeader({ name: "target/", typeflag: "5", mode: 0o755, size: 0 }),
      createTarHeader({ name: "target/dir/", typeflag: "5", mode: 0o755, size: 512 }),
      createTarHeader({ name: "target/dir/evil", typeflag: "2", mode: 0o777, size: 0, linkname: "/etc/passwd" }),
      Buffer.alloc(1024, 0),
    ]);
    const smuggledArchive = path.join(tmp, "smuggled.tar.gz");
    await fsp.writeFile(smuggledArchive, zlib.gzipSync(smuggledTar));
    const smuggleCargo = path.join(tmp, "smuggle-cargo");
    const smuggleTarget = path.join(tmp, "smuggle-crates", "target");
    await assert.rejects(
      () =>
        extractArchive({
          archivePath: smuggledArchive,
          codec: "gzip",
          cargoHome: smuggleCargo,
          workspaceTarget: smuggleTarget,
        }),
      /must have zero size/,
    );
    assert.equal(fs.existsSync(smuggleTarget), false);
  } finally {
    await fsp.rm(tmp, { recursive: true, force: true });
  }
});

test("E2E restore/save lifecycle, lookup-only, fallback, 2-gen GC, concurrency 412, lost ACK, and security rejections", async () => {
  const r2 = await startMockR2Server();
  const tmp = await fsp.mkdtemp(path.join(os.tmpdir(), "r2-rust-cache-e2e-"));
  const gzipOnly = { codec: "gzip", ext: "gz", contentType: "application/gzip", zstdBin: null };

  try {
    const extPackages = [
      { name: "serde", version: "1.0.215", targets: ["serde"] },
      { name: "aws-lc-sys", version: "0.28.0", targets: ["aws_lc_sys"] },
    ];

    const runStep = async ({
      dir,
      lockChecksum = "aaaa",
      runId = "100",
      runAttempt = "1",
      sharedKey = "check",
      lookupOnly = false,
      saveIf = true,
      preEnv = {},
      nowMs = () => Date.now(),
      failFullMetadata = false,
      r2Creds = {
        r2AccessKeyId: TEST_ACCESS_KEY,
        r2SecretAccessKey: TEST_SECRET_KEY,
        r2AccountId: TEST_ACCOUNT_ID,
        r2BucketName: TEST_BUCKET,
      },
      beforeSave,
    }) => {
      const { workspaceRoot, cargoHome } = await setupWorkspaceFixture(dir, { lockChecksum });
      const ghOutput = path.join(dir, "gh-output");
      const ghEnv = path.join(dir, "gh-env");
      const ghState = path.join(dir, "gh-state");
      const runnerTemp = path.join(dir, "temp");
      await fsp.mkdir(runnerTemp, { recursive: true });
      const env = {
        PATH: process.env.PATH,
        CARGO_HOME: cargoHome,
        GITHUB_REPOSITORY: TEST_REPO,
        GITHUB_RUN_ID: runId,
        GITHUB_RUN_ATTEMPT: runAttempt,
        GITHUB_SHA: TEST_COMMIT,
        GITHUB_OUTPUT: ghOutput,
        GITHUB_ENV: ghEnv,
        GITHUB_STATE: ghState,
        RUNNER_TEMP: runnerTemp,
        ...preEnv,
      };
      const execFile = makeFakeExecFile({
        workspaceRoot,
        cargoHome,
        externalPackages: extPackages,
        failFullMetadata,
      });
      const logger = createMemoryLogger();

      const restoreRes = await runRestore({
        workspaces: "crates -> target",
        sharedKey,
        lookupOnly,
        ...r2Creds,
        endpointUrl: r2.endpointUrl,
        cwd: dir,
        env,
        platformOverride: "Linux-x64",
        execFile,
        nowMs,
        logger,
      });

      const outputs = parseGitHubFileCommands(ghOutput);
      const exportedEnv = parseGitHubFileCommands(ghEnv);
      const savedState = parseGitHubFileCommands(ghState);

      if (typeof beforeSave === "function") {
        await beforeSave({ workspaceRoot, cargoHome, env, restoreRes, outputs, exportedEnv, savedState });
      }

      const saveEnv = { ...env };
      if (savedState[STATE_KEY]) {
        saveEnv[`STATE_${STATE_KEY}`] = savedState[STATE_KEY];
      }
      const saveRes = await runSave({
        saveIf,
        ...r2Creds,
        endpointUrl: r2.endpointUrl,
        env: saveEnv,
        execFile,
        compression: gzipOnly,
        logger,
      });

      return { workspaceRoot, cargoHome, restoreRes, saveRes, outputs, exportedEnv, savedState, logger };
    };

    // 1. Cold miss -> build -> save (Gen 1) with explicit mtime & +x preservation.
    const fixedMtimeSec = 1700000000;
    const gen1 = await runStep({
      dir: path.join(tmp, "run1"),
      runId: "101",
      beforeSave: async ({ workspaceRoot, cargoHome }) => {
        const depFile = path.join(workspaceRoot, "target/debug/deps/libserde-1111.rlib");
        const buildScript = path.join(workspaceRoot, "target/debug/build/aws-lc-sys-2222/build-script-build");
        const wsBin = path.join(workspaceRoot, "target/debug/okou-runner");
        const crateFile = path.join(cargoHome, "registry/cache/index.crates.io-1/serde-1.0.215.crate");
        await fsp.mkdir(path.dirname(depFile), { recursive: true });
        await fsp.mkdir(path.dirname(buildScript), { recursive: true });
        await fsp.mkdir(path.dirname(crateFile), { recursive: true });
        await fsp.writeFile(depFile, "serde-rlib-v1");
        await fsp.utimes(depFile, fixedMtimeSec, fixedMtimeSec);
        await fsp.writeFile(buildScript, "#!/bin/sh\necho ok\n", { mode: 0o755 });
        await fsp.writeFile(wsBin, "workspace-binary-to-strip");
        await fsp.writeFile(crateFile, "serde-crate-v1");
      },
    });
    assert.equal(gen1.restoreRes.status, "miss");
    assert.equal(gen1.outputs["cache-hit"], "false");
    assert.equal(gen1.exportedEnv.CARGO_INCREMENTAL, "0");
    assert.equal(gen1.saveRes.status, "published");
    const gen1Key = gen1.saveRes.payloadKey;
    assert.equal(r2.objects.has(gen1Key), true);

    // 2. Lookup-only exact hit (HEAD only, zero payload GET) + lookup-only followed by restore shares identical envHash.
    const reqCountBeforeLookup = r2.requests.length;
    const lookupHit = await runStep({
      dir: path.join(tmp, "run-lookup-hit"),
      lookupOnly: true,
      saveIf: false,
    });
    assert.equal(lookupHit.restoreRes.status, "lookup-hit");
    assert.equal(lookupHit.outputs["cache-hit"], "true");
    assert.equal(lookupHit.saveRes.status, "save-disabled");
    const lookupReqs = r2.requests.slice(reqCountBeforeLookup);
    assert.deepEqual(
      lookupReqs.map((r) => r.method),
      ["GET", "HEAD"],
    );

    // Propagate exported GITHUB_ENV (CARGO_INCREMENTAL=0) to subsequent exact hit restore step.
    const exactHit = await runStep({
      dir: path.join(tmp, "run-exact-hit"),
      preEnv: lookupHit.exportedEnv,
      saveIf: true,
    });
    assert.equal(exactHit.restoreRes.status, "hit");
    assert.equal(exactHit.outputs["cache-hit"], "true");
    assert.equal(exactHit.saveRes.status, "up-to-date");
    const restoredDep = path.join(exactHit.workspaceRoot, "target/debug/deps/libserde-1111.rlib");
    const restoredScript = path.join(exactHit.workspaceRoot, "target/debug/build/aws-lc-sys-2222/build-script-build");
    assert.equal(await fsp.readFile(restoredDep, "utf8"), "serde-rlib-v1");
    assert.equal(Math.floor((await fsp.stat(restoredDep)).mtimeMs / 1000), fixedMtimeSec);
    assert.equal((await fsp.stat(restoredScript)).mode & 0o111, 0o111);
    assert.equal(fs.existsSync(path.join(exactHit.workspaceRoot, "target/debug/okou-runner")), false);

    // 3. Lookup-only miss (different lockChecksum -> zero HEAD and zero payload GET).
    const reqBeforeMiss = r2.requests.length;
    const lookupMiss = await runStep({
      dir: path.join(tmp, "run-lookup-miss"),
      lockChecksum: "bbbb",
      lookupOnly: true,
      saveIf: false,
    });
    assert.equal(lookupMiss.restoreRes.status, "lookup-miss");
    assert.equal(lookupMiss.outputs["cache-hit"], "false");
    assert.deepEqual(
      r2.requests.slice(reqBeforeMiss).map((r) => r.method),
      ["GET"],
    );

    // 4. Fallback restore + >7-day stale artifact cleanup + Gen 2 publish (retains Gen 1 as previousPayloadKey).
    const gen2 = await runStep({
      dir: path.join(tmp, "run2"),
      runId: "102",
      lockChecksum: "bbbb",
      nowMs: () => fixedMtimeSec * 1000 + ONE_WEEK_MS + 60_000,
      beforeSave: async ({ workspaceRoot }) => {
        // libserde-1111 had fixedMtimeSec -> older than 7 days relative to nowMs, so fallback cleanup pruned it.
        assert.equal(fs.existsSync(path.join(workspaceRoot, "target/debug/deps/libserde-1111.rlib")), false);
        await fsp.writeFile(path.join(workspaceRoot, "target/debug/deps/libserde-2222.rlib"), "serde-rlib-v2");
      },
    });
    assert.equal(gen2.restoreRes.status, "fallback-hit");
    assert.equal(gen2.outputs["cache-hit"], "false");
    assert.equal(gen2.saveRes.status, "published");
    const gen2Key = gen2.saveRes.payloadKey;
    assert.equal(gen2.saveRes.manifest.previousPayloadKey, gen1Key);
    assert.equal(r2.objects.has(gen1Key), true);
    assert.equal(r2.objects.has(gen2Key), true);

    // 5. Gen 3 publish -> prunes Gen 1 while retaining Gen 2 & Gen 3.
    const gen3 = await runStep({
      dir: path.join(tmp, "run3"),
      runId: "103",
      lockChecksum: "cccc",
      beforeSave: async ({ workspaceRoot }) => {
        await fsp.writeFile(path.join(workspaceRoot, "target/debug/deps/libserde-3333.rlib"), "serde-rlib-v3");
      },
    });
    assert.equal(gen3.saveRes.status, "published");
    const gen3Key = gen3.saveRes.payloadKey;
    assert.equal(r2.objects.has(gen1Key), false, "Gen 1 must be pruned when Gen 3 publishes");
    assert.equal(r2.objects.has(gen2Key), true, "Gen 2 must remain as previousPayloadKey");
    assert.equal(r2.objects.has(gen3Key), true, "Gen 3 must be live");

    // 6. Concurrent 412 on manifest PUT -> prunes our superseded payload.
    const manifestKey = [...r2.objects.keys()].find((k) => k.endsWith("/manifest.json"));
    let raceInjected = false;
    r2.setHooks({
      onRequest({ req, key, objects }) {
        if (!raceInjected && req.method === "PUT" && key === manifestKey) {
          raceInjected = true;
          // Simulate another writer changing manifest ETag between our GET and PUT.
          const current = objects.get(key);
          objects.set(key, { ...current, etag: '"concurrent-winner-etag"' });
        }
        return false;
      },
    });
    const raced = await runStep({
      dir: path.join(tmp, "run-race"),
      runId: "104",
      lockChecksum: "dddd",
    });
    r2.setHooks(null);
    assert.equal(raced.saveRes.status, "superseded");
    assert.equal(
      [...r2.objects.keys()].some((k) => k.includes("-104-1.")),
      false,
      "Superseded payload must be pruned after 412",
    );

    // 7. Lost ACK on manifest PUT: server commits manifest then resets socket; readback confirms commit & prunes Gen 2.
    let dropAck = true;
    r2.setHooks({
      onRequest({ req, key, body, objects }) {
        if (dropAck && req.method === "PUT" && key === manifestKey) {
          dropAck = false;
          const etag = `"${crypto.createHash("md5").update(body).digest("hex")}"`;
          objects.set(key, { body, etag, contentType: "application/json" });
          req.socket.destroy();
          return true;
        }
        return false;
      },
    });
    const gen4 = await runStep({
      dir: path.join(tmp, "run4"),
      runId: "105",
      lockChecksum: "eeee",
    });
    r2.setHooks(null);
    assert.equal(gen4.saveRes.status, "published");
    assert.equal(r2.objects.has(gen4.saveRes.payloadKey), true, "Confirmed payload must NOT be deleted on lost ACK");
    assert.equal(r2.objects.has(gen2Key), false, "Gen 2 must still be pruned after lost-ACK readback confirmation");

    // 8. Non-404 manifest error during save must abort instead of blind If-None-Match: * write.
    r2.setHooks({
      onRequest({ req, res, key }) {
        if (req.method === "GET" && key === manifestKey) {
          res.writeHead(500);
          res.end("<Error><Code>InternalError</Code></Error>");
          return true;
        }
        return false;
      },
    });
    const errSave = await runStep({
      dir: path.join(tmp, "run-err"),
      runId: "106",
      lockChecksum: "ffff",
    });
    r2.setHooks(null);
    assert.equal(errSave.saveRes.status, "manifest-unavailable");

    // 9. cargo metadata failure during save must NOT wipe target/ dependencies.
    const metaFail = await runStep({
      dir: path.join(tmp, "run-meta-fail"),
      runId: "107",
      lockChecksum: "1111",
      failFullMetadata: true,
      beforeSave: async ({ workspaceRoot }) => {
        await fsp.mkdir(path.join(workspaceRoot, "target/debug/deps"), { recursive: true });
        await fsp.writeFile(path.join(workspaceRoot, "target/debug/deps/libserde-keep.rlib"), "must-survive");
      },
    });
    assert.equal(metaFail.saveRes.status, "metadata-failed");
    assert.equal(
      await fsp.readFile(path.join(metaFail.workspaceRoot, "target/debug/deps/libserde-keep.rlib"), "utf8"),
      "must-survive",
    );

    // 10. Fork PR (missing R2 credentials) + ambient AWS_* / R2_BUCKET_NAME ignored.
    const reqBeforeFork = r2.requests.length;
    const forkRun = await runStep({
      dir: path.join(tmp, "run-fork"),
      preEnv: {
        AWS_ACCESS_KEY_ID: "ambient-static-key",
        AWS_SECRET_ACCESS_KEY: "ambient-static-secret",
        R2_BUCKET_NAME: "wrong-static-bucket",
      },
      r2Creds: {
        r2AccessKeyId: "",
        r2SecretAccessKey: "",
        r2AccountId: TEST_ACCOUNT_ID,
        r2BucketName: TEST_BUCKET,
      },
      saveIf: true,
    });
    assert.equal(forkRun.restoreRes.status, "unavailable");
    assert.equal(forkRun.outputs["cache-hit"], "false");
    assert.equal(forkRun.exportedEnv.CARGO_INCREMENTAL, "0");
    assert.equal(r2.requests.length, reqBeforeFork, "Must not make R2 requests when inputs are empty");

    // 11. Security rejections on restore: bad sha256, oversized object, bad manifest, unsafe archive member.
    const liveManifest = JSON.parse(r2.objects.get(manifestKey).body.toString("utf8"));

    // 11a. Corrupted payload sha256.
    const origPayload = r2.objects.get(liveManifest.payloadKey);
    const corrupted = Buffer.from(origPayload.body);
    corrupted[0] ^= 0xff;
    r2.objects.set(liveManifest.payloadKey, { ...origPayload, body: corrupted });
    const badSha = await runStep({
      dir: path.join(tmp, "run-bad-sha"),
      lockChecksum: "eeee",
      saveIf: false,
    });
    assert.equal(badSha.restoreRes.status, "checksum-mismatch");
    assert.equal(badSha.outputs["cache-hit"], "false");

    // 11b. Oversized object (larger than manifest.compressedSizeBytes).
    r2.objects.set(liveManifest.payloadKey, {
      ...origPayload,
      body: Buffer.concat([origPayload.body, Buffer.from("extra-bytes")]),
    });
    const oversized = await runStep({
      dir: path.join(tmp, "run-oversized"),
      lockChecksum: "eeee",
      saveIf: false,
    });
    assert.equal(oversized.restoreRes.status, "restore-failed");
    assert.equal(oversized.outputs["cache-hit"], "false");

    // 11c. Unsafe tar member (dotdot traversal) with valid sha256 & size must fail validation before touching target/.
    const evilTar = buildSyntheticTar([{ name: "target/../../pwned", content: "bad" }]);
    const evilGz = zlib.gzipSync(evilTar);
    const evilSha = crypto.createHash("sha256").update(evilGz).digest("hex");
    r2.objects.set(liveManifest.payloadKey, { ...origPayload, body: evilGz });
    const evilManifest = {
      ...liveManifest,
      sha256: evilSha,
      compressedSizeBytes: evilGz.length,
    };
    r2.objects.set(manifestKey, {
      body: Buffer.from(JSON.stringify(evilManifest)),
      etag: '"evil-etag"',
      contentType: "application/json",
    });
    const evilRes = await runStep({
      dir: path.join(tmp, "run-evil-tar"),
      lockChecksum: "eeee",
      saveIf: false,
    });
    assert.equal(evilRes.restoreRes.status, "restore-failed");
    assert.equal(fs.existsSync(path.join(tmp, "run-evil-tar", "pwned")), false);

    // 11d. Cross-prefix / cross-repo manifest validation must reject.
    const expectedPrefix = buildPrefix({
      platform: "Linux-x64",
      sharedKey: "check",
      envHash: liveManifest.envHash,
    });
    assert.equal(
      validateManifest(
        { ...liveManifest, payloadKey: `${expectedPrefix}/../other/0123456789abcdef-1-1.tar.gz` },
        { repository: TEST_REPO, platform: "Linux-x64", sharedKey: "check", envHash: liveManifest.envHash },
      ),
      false,
    );
    assert.equal(
      validateManifest(
        { ...liveManifest, repository: "attacker/fork" },
        { repository: TEST_REPO, platform: "Linux-x64", sharedKey: "check", envHash: liveManifest.envHash },
      ),
      false,
    );

    // 12. R2Client downloadObject enforces response-body timeout and premature TCP close without leaking partial files.
    const fastClient = new R2Client({
      endpointUrl: r2.endpointUrl,
      bucketName: TEST_BUCKET,
      accessKeyId: TEST_ACCESS_KEY,
      secretAccessKey: TEST_SECRET_KEY,
      metadataTimeoutMs: 250,
      transferTimeoutMs: 150,
    });
    const stalledDest = path.join(tmp, "stalled.tar.gz");
    const openStalledSockets = [];
    r2.setHooks({
      onRequest({ req, res, key }) {
        if (req.method === "GET" && key === "stalled-object") {
          res.writeHead(200, { "content-length": "100" });
          res.write("partial");
          openStalledSockets.push(res);
          return true;
        }
        return false;
      },
    });
    await assert.rejects(() => fastClient.downloadObject("stalled-object", stalledDest, 100), /timed out/);
    assert.equal(fs.existsSync(stalledDest), false, "Partial file must be removed after download timeout");
    for (const s of openStalledSockets) {
      s.destroy();
    }

    const truncatedDest = path.join(tmp, "truncated.tar.gz");
    r2.setHooks({
      onRequest({ req, res, key }) {
        if (req.method === "GET" && key === "truncated-object") {
          res.writeHead(200, { "content-length": "100" });
          res.write("short");
          res.socket.destroy();
          return true;
        }
        return false;
      },
    });
    await assert.rejects(
      () => fastClient.downloadObject("truncated-object", truncatedDest, 100),
      /closed prematurely|stream error|network error/,
    );
    assert.equal(fs.existsSync(truncatedDest), false, "Partial file must be removed after premature close");
    r2.setHooks(null);
  } finally {
    await r2.close();
    await fsp.rm(tmp, { recursive: true, force: true });
  }
});
