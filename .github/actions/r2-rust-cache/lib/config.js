"use strict";

const { execFileSync } = require("node:child_process");
const crypto = require("node:crypto");
const fs = require("node:fs");
const os = require("node:os");
const path = require("node:path");

const KEY_PREFIX_ROOT = "rust-cache/v1";
const HASH_LENGTH = 16;
const ENV_PREFIXES = ["CARGO", "CC", "CFLAGS", "CXX", "CMAKE", "RUST"];
const EXCLUDED_ENV_KEYS = new Set([
  "CARGO_HOME",
  "CARGO_INCREMENTAL",
  "CARGO_LOG",
  "CARGO_REGISTRY_TOKEN",
  "CARGO_TERM_COLOR",
  "CARGO_TERM_PROGRESS_WHEN",
  "CARGO_TERM_PROGRESS_WIDTH",
  "CARGO_TERM_QUIET",
  "CARGO_TERM_VERBOSE",
  "RUST_BACKTRACE",
  "RUST_LOG",
]);
const EXCLUDED_ENV_PREFIXES = ["CARGO_HTTP_", "CARGO_NET_", "CARGO_REGISTRIES_", "RUSTUP_"];
const SAVE_TARGET_KINDS = new Set([
  "lib",
  "cdylib",
  "dylib",
  "rlib",
  "staticlib",
  "proc-macro",
]);

function sha256Hex(input) {
  return crypto.createHash("sha256").update(input).digest("hex");
}

function isRegularFile(filePath) {
  try {
    const stat = fs.lstatSync(filePath);
    return stat.isFile();
  } catch {
    return false;
  }
}

function isPathInside(parentDir, candidatePath) {
  const rel = path.relative(path.resolve(parentDir), path.resolve(candidatePath));
  return rel !== "" && !rel.startsWith("..") && !path.isAbsolute(rel);
}

function realpathOrResolve(filePath) {
  const resolved = path.resolve(filePath);
  try {
    return fs.realpathSync(resolved);
  } catch {
    return resolved;
  }
}

function parseWorkspace(rawWorkspaces, cwd = process.cwd()) {
  const lines = String(rawWorkspaces || ".")
    .split(/\r?\n/)
    .map((line) => line.trim())
    .filter(Boolean);
  if (lines.length !== 1) {
    throw new Error(`r2-rust-cache supports exactly one workspace entry, got ${lines.length}`);
  }
  const parts = lines[0].split("->").map((part) => part.trim());
  if (parts.length > 2 || !parts[0]) {
    throw new Error(`Invalid workspaces input: '${lines[0]}'`);
  }
  const root = path.resolve(cwd, parts[0]);
  const targetSubdir = parts[1] || "target";
  if (path.isAbsolute(targetSubdir)) {
    throw new Error(`Workspace target path must be relative: '${targetSubdir}'`);
  }
  const target = path.resolve(root, targetSubdir);
  if (!isPathInside(root, target)) {
    throw new Error(`Workspace target '${targetSubdir}' must stay inside '${parts[0]}'`);
  }
  if (path.basename(target) !== "target") {
    throw new Error(`Workspace target directory basename must be 'target', got '${path.basename(target)}'`);
  }
  return { root, target };
}

function validateSharedKey(sharedKey) {
  const key = String(sharedKey || "").trim();
  if (
    key.length === 0 ||
    key.length > 160 ||
    key === "." ||
    key === ".." ||
    !/^[A-Za-z0-9._-]+$/.test(key)
  ) {
    throw new Error(`Invalid shared-key '${sharedKey}'`);
  }
  return key;
}

function validateR2Config({ accessKeyId, secretAccessKey, accountId, bucketName, endpointUrl }) {
  if (!accessKeyId || !secretAccessKey || !accountId || !bucketName) {
    return { configured: false, reason: "missing-credentials" };
  }
  if (!/^[a-zA-Z0-9_-]+$/.test(accountId)) {
    return { configured: false, reason: "invalid-account-id" };
  }
  if (!/^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$/.test(bucketName)) {
    return { configured: false, reason: "invalid-bucket-name" };
  }
  return {
    configured: true,
    accessKeyId,
    secretAccessKey,
    accountId,
    bucketName,
    endpointUrl: endpointUrl || `https://${accountId}.r2.cloudflarestorage.com`,
  };
}

function resolveCargoHome(env = process.env) {
  const configured = env.CARGO_HOME && env.CARGO_HOME.trim();
  return path.resolve(configured || path.join(os.homedir(), ".cargo"));
}

function resolvePlatform(platformOverride) {
  const value = platformOverride || `${os.type()}-${os.arch()}`;
  if (!/^[A-Za-z0-9_-]+$/.test(value)) {
    throw new Error(`Invalid platform identifier '${value}'`);
  }
  return value;
}

function defaultExecFile(cmd, args, options) {
  return execFileSync(cmd, args, {
    encoding: "utf8",
    maxBuffer: 64 * 1024 * 1024,
    ...options,
  });
}

function parseRustcVersion(stdout) {
  const fields = Object.create(null);
  for (const line of String(stdout).split(/\r?\n/)) {
    const idx = line.indexOf(":");
    if (idx === -1) {
      continue;
    }
    const key = line.slice(0, idx).trim();
    const val = line.slice(idx + 1).trim();
    if (key) {
      fields[key] = val;
    }
  }
  if (fields.release && fields.host && fields["commit-hash"]) {
    return `${fields.release} ${fields.host} ${fields["commit-hash"]}`;
  }
  return String(stdout).trim();
}

function computeEnvHash({ env = process.env, cwd = process.cwd(), execFile = defaultExecFile } = {}) {
  const rustcOut = execFile("rustc", ["-vV"], { cwd, env });
  const rustVersion = parseRustcVersion(rustcOut);

  const hasher = crypto.createHash("sha256");
  hasher.update(`rustc=${rustVersion}\n`);

  const envKeys = Object.keys(env)
    .filter((key) => {
      const value = env[key];
      if (typeof value !== "string" || value.length === 0) {
        return false;
      }
      if (EXCLUDED_ENV_KEYS.has(key) || EXCLUDED_ENV_PREFIXES.some((prefix) => key.startsWith(prefix))) {
        return false;
      }
      return ENV_PREFIXES.some((prefix) => key.startsWith(prefix));
    })
    .sort();

  for (const key of envKeys) {
    hasher.update(`${key}=${env[key]}\n`);
  }

  return {
    envHash: hasher.digest("hex").slice(0, HASH_LENGTH),
    rustVersion,
    envKeys,
  };
}

function extractExternalCargoLockStanzas(lockContent) {
  const normalized = String(lockContent).replace(/\r\n/g, "\n");
  const lines = normalized.split("\n");
  let version = 0;
  const stanzas = [];
  let current = null;

  for (const line of lines) {
    const trimmed = line.trim();
    if (current === null && version === 0) {
      const m = trimmed.match(/^version\s*=\s*(\d+)$/);
      if (m) {
        version = Number(m[1]);
      }
    }
    if (trimmed === "[[package]]") {
      if (current !== null) {
        stanzas.push(current.join("\n").trim());
      }
      current = [];
    } else if (current !== null) {
      current.push(line);
    }
  }
  if (current !== null) {
    stanzas.push(current.join("\n").trim());
  }

  if ((version !== 3 && version !== 4) || stanzas.length === 0) {
    return { parsed: false, normalized };
  }

  const externalStanzas = [];
  for (const stanza of stanzas) {
    if (/^source\s*=/m.test(stanza) || /^checksum\s*=/m.test(stanza)) {
      externalStanzas.push(stanza);
    }
  }
  externalStanzas.sort();
  return {
    parsed: true,
    normalized: `version=${version}\n${externalStanzas.join("\n---\n")}\n`,
  };
}

function compareCodePoints(a, b) {
  return a < b ? -1 : a > b ? 1 : 0;
}

function normalizeWorkspaceMemberMetadata(metadataJson) {
  const parsed = JSON.parse(metadataJson);
  const packages = Array.isArray(parsed.packages) ? parsed.packages : [];
  const normalized = packages
    .map((pkg) => {
      const features = Object.create(null);
      if (pkg.features && typeof pkg.features === "object") {
        for (const key of Object.keys(pkg.features).sort()) {
          const vals = Array.isArray(pkg.features[key]) ? [...pkg.features[key]].sort() : [];
          features[key] = vals;
        }
      }
      const dependencies = (Array.isArray(pkg.dependencies) ? pkg.dependencies : [])
        .map((dep) => ({
          name: dep.name || "",
          source: dep.source || null,
          req: dep.path ? "0.0.0" : dep.req || "",
          kind: dep.kind || null,
          target: dep.target || null,
          uses_default_features: Boolean(dep.uses_default_features),
          features: Array.isArray(dep.features) ? [...dep.features].sort() : [],
          optional: Boolean(dep.optional),
          rename: dep.rename || null,
        }))
        .sort((a, b) => compareCodePoints(JSON.stringify(a), JSON.stringify(b)));

      return {
        name: pkg.name || "",
        edition: pkg.edition || "",
        features,
        dependencies,
      };
    })
    .sort((a, b) => compareCodePoints(a.name, b.name));

  return JSON.stringify(normalized);
}

function computeLockHash({ cwd = process.cwd(), workspaceRoot, env = process.env, execFile = defaultExecFile, logger } = {}) {
  const hasher = crypto.createHash("sha256");
  const hashedFiles = [];

  const candidateFiles = [
    path.join(cwd, ".cargo", "config.toml"),
    path.join(cwd, "rust-toolchain"),
    path.join(cwd, "rust-toolchain.toml"),
    path.join(workspaceRoot, ".cargo", "config.toml"),
    path.join(workspaceRoot, "rust-toolchain"),
    path.join(workspaceRoot, "rust-toolchain.toml"),
  ];
  const uniqueFiles = [...new Set(candidateFiles.map((filePath) => path.resolve(filePath)))].sort();

  for (const filePath of uniqueFiles) {
    if (!isRegularFile(filePath)) {
      continue;
    }
    const rel = path.relative(cwd, filePath).split(path.sep).join("/");
    hasher.update(`file:${rel}\0`);
    hasher.update(fs.readFileSync(filePath));
    hasher.update("\0");
    hashedFiles.push(rel);
  }

  const rootManifest = path.join(workspaceRoot, "Cargo.toml");
  if (isRegularFile(rootManifest)) {
    const rel = path.relative(cwd, rootManifest).split(path.sep).join("/");
    hasher.update(`workspace-manifest:${rel}\0`);
    hasher.update(fs.readFileSync(rootManifest));
    hasher.update("\0");
    hashedFiles.push(rel);
  }

  const cargoLock = path.join(workspaceRoot, "Cargo.lock");
  if (isRegularFile(cargoLock)) {
    const rel = path.relative(cwd, cargoLock).split(path.sep).join("/");
    const content = fs.readFileSync(cargoLock, "utf8");
    const extracted = extractExternalCargoLockStanzas(content);
    hasher.update(`cargo-lock:${rel}\0`);
    hasher.update(extracted.normalized);
    hasher.update("\0");
    hashedFiles.push(rel);
  }

  if (isRegularFile(rootManifest)) {
    try {
      const metadataOut = execFile(
        "cargo",
        ["metadata", "--no-deps", "--format-version", "1", "--manifest-path", rootManifest],
        { cwd: workspaceRoot, env: { ...env, CARGO_ENCODED_RUSTFLAGS: "" } },
      );
      hasher.update("workspace-members\0");
      hasher.update(normalizeWorkspaceMemberMetadata(metadataOut));
      hasher.update("\0");
    } catch (err) {
      if (logger) {
        logger.warning(`Could not collect offline cargo metadata for lock hash: ${err.message}`);
      }
    }
  }

  return {
    lockHash: hasher.digest("hex").slice(0, HASH_LENGTH),
    hashedFiles,
  };
}

function getExternalPackages({ workspaceRoot, env = process.env, execFile = defaultExecFile, logger } = {}) {
  const rootManifest = path.join(workspaceRoot, "Cargo.toml");
  if (!isRegularFile(rootManifest)) {
    return { ok: false, reason: "missing-manifest", packages: [] };
  }
  const resolvedRootManifest = path.resolve(rootManifest);
  const canonicalWorkspaceRoot = realpathOrResolve(workspaceRoot);
  const canonicalRootManifest = realpathOrResolve(rootManifest);
  try {
    const stdout = execFile(
      "cargo",
      ["metadata", "--all-features", "--format-version", "1", "--manifest-path", rootManifest],
      { cwd: workspaceRoot, env: { ...env, CARGO_ENCODED_RUSTFLAGS: "" } },
    );
    const meta = JSON.parse(stdout);
    const workspaceMemberIds = new Set(Array.isArray(meta.workspace_members) ? meta.workspace_members : []);
    const packages = [];
    for (const pkg of Array.isArray(meta.packages) ? meta.packages : []) {
      if (!pkg.manifest_path) {
        continue;
      }
      if (pkg.id && workspaceMemberIds.has(pkg.id)) {
        continue;
      }
      const canonicalManifest = realpathOrResolve(pkg.manifest_path);
      if (
        canonicalManifest === canonicalRootManifest ||
        isPathInside(canonicalWorkspaceRoot, canonicalManifest) ||
        path.resolve(pkg.manifest_path) === resolvedRootManifest ||
        isPathInside(workspaceRoot, pkg.manifest_path)
      ) {
        continue;
      }
      const targets = (Array.isArray(pkg.targets) ? pkg.targets : [])
        .filter((target) => Array.isArray(target.kind) && target.kind.some((kind) => SAVE_TARGET_KINDS.has(kind)))
        .map((target) => target.name);
      packages.push({
        name: pkg.name,
        version: pkg.version,
        path: path.dirname(pkg.manifest_path),
        targets,
      });
    }
    return { ok: true, packages };
  } catch (err) {
    if (logger) {
      logger.warning(`Could not enumerate external cargo packages for cleanup: ${err.message}`);
    }
    return { ok: false, reason: "cargo-metadata-failed", packages: [] };
  }
}

function buildPrefix({ platform, sharedKey, envHash }) {
  return `${KEY_PREFIX_ROOT}/${platform}/${sharedKey}/${envHash}`;
}

module.exports = {
  KEY_PREFIX_ROOT,
  HASH_LENGTH,
  sha256Hex,
  isPathInside,
  realpathOrResolve,
  parseWorkspace,
  validateSharedKey,
  validateR2Config,
  resolveCargoHome,
  resolvePlatform,
  parseRustcVersion,
  computeEnvHash,
  extractExternalCargoLockStanzas,
  normalizeWorkspaceMemberMetadata,
  computeLockHash,
  getExternalPackages,
  buildPrefix,
};
