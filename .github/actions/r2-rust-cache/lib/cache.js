"use strict";

const fsp = require("node:fs/promises");
const os = require("node:os");
const path = require("node:path");

const {
  createLogger,
  exportVariable,
  getState,
  saveState,
  setOutput,
} = require("./actions");
const {
  createArchive,
  extractArchive,
  resolveCompression,
  resolveTarBinary,
} = require("./archive");
const { cleanGit, cleanRegistry, cleanTargetDir } = require("./cleanup");
const {
  buildPrefix,
  computeEnvHash,
  computeLockHash,
  getExternalPackages,
  parseWorkspace,
  resolveCargoHome,
  resolvePlatform,
  validateR2Config,
  validateSharedKey,
} = require("./config");
const { R2Client } = require("./r2");

const STATE_KEY = "R2_RUST_CACHE_STATE";
const DEFAULT_MAX_ARCHIVE_BYTES = 4 * 1024 * 1024 * 1024; // 4 GiB (under R2 5 GiB single-PUT limit)

function escapeRegExp(str) {
  return str.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function buildPayloadKeyPattern(prefix) {
  return new RegExp(
    `^${escapeRegExp(prefix)}/[0-9a-f]{16}-[1-9][0-9]*-[1-9][0-9]*\\.tar\\.(zst|gz)$`,
  );
}

function validateManifest(manifest, { repository, platform, sharedKey, envHash, maxArchiveBytes = DEFAULT_MAX_ARCHIVE_BYTES }) {
  if (!manifest || typeof manifest !== "object" || Array.isArray(manifest)) {
    return false;
  }
  const prefix = buildPrefix({ platform, sharedKey, envHash });
  const payloadPattern = buildPayloadKeyPattern(prefix);
  const expectedExt = manifest.compression === "zstd" ? ".tar.zst" : manifest.compression === "gzip" ? ".tar.gz" : null;
  if (!expectedExt) {
    return false;
  }
  if (manifest.version !== 1) return false;
  if (repository && manifest.repository !== repository) return false;
  if (manifest.platform !== platform) return false;
  if (manifest.sharedKey !== sharedKey) return false;
  if (manifest.envHash !== envHash) return false;
  if (typeof manifest.lockHash !== "string" || !/^[0-9a-f]{16}$/.test(manifest.lockHash)) return false;
  if (typeof manifest.payloadKey !== "string" || !payloadPattern.test(manifest.payloadKey)) return false;
  if (!manifest.payloadKey.endsWith(expectedExt)) return false;
  if (manifest.previousPayloadKey !== null && manifest.previousPayloadKey !== "") {
    if (typeof manifest.previousPayloadKey !== "string" || !payloadPattern.test(manifest.previousPayloadKey)) {
      return false;
    }
  }
  if (typeof manifest.sha256 !== "string" || !/^[0-9a-f]{64}$/.test(manifest.sha256)) return false;
  if (
    typeof manifest.compressedSizeBytes !== "number" ||
    !Number.isInteger(manifest.compressedSizeBytes) ||
    manifest.compressedSizeBytes <= 0 ||
    manifest.compressedSizeBytes > maxArchiveBytes
  ) {
    return false;
  }
  if (
    typeof manifest.createdAtEpoch !== "number" ||
    !Number.isInteger(manifest.createdAtEpoch) ||
    manifest.createdAtEpoch <= 0 ||
    manifest.createdAtEpoch >= 10_000_000_000
  ) {
    return false;
  }
  if (typeof manifest.commitSha !== "string" || !/^[0-9a-f]{40}$/.test(manifest.commitSha)) return false;
  return true;
}

function parseManifestBuffer(buf) {
  try {
    return JSON.parse(buf.toString("utf8"));
  } catch {
    return null;
  }
}

function resolveTempRoot(env = process.env) {
  return env.RUNNER_TEMP && env.RUNNER_TEMP.trim() ? env.RUNNER_TEMP.trim() : os.tmpdir();
}

function parsePositiveInt(raw, fallback) {
  if (typeof raw === "number" && Number.isInteger(raw) && raw > 0) {
    return raw;
  }
  const text = String(raw || "").trim();
  if (/^[1-9][0-9]*$/.test(text)) {
    return Number.parseInt(text, 10);
  }
  return fallback;
}

async function runRestore(options) {
  const {
    workspaces = ".",
    sharedKey: rawSharedKey,
    lookupOnly = false,
    r2AccessKeyId = "",
    r2SecretAccessKey = "",
    r2AccountId = "",
    r2BucketName = "",
    endpointUrl,
    cwd = process.cwd(),
    env = process.env,
    platformOverride,
    execFile,
    tarBin,
    maxArchiveBytes = DEFAULT_MAX_ARCHIVE_BYTES,
    metadataTimeoutMs,
    transferTimeoutMs,
    nowMs = () => Date.now(),
    logger = createLogger({ env }),
  } = options;

  logger.addMask(r2AccessKeyId);
  logger.addMask(r2SecretAccessKey);

  // Always disable incremental compilation to bound target/ cache size.
  exportVariable("CARGO_INCREMENTAL", "0", env);

  const r2 = validateR2Config({
    accessKeyId: r2AccessKeyId,
    secretAccessKey: r2SecretAccessKey,
    accountId: r2AccountId,
    bucketName: r2BucketName,
    endpointUrl: env.GITHUB_ACTIONS === "true" ? undefined : endpointUrl,
  });
  if (!r2.configured) {
    logger.info(`R2 credentials or bucket configuration unavailable (${r2.reason}); skipping Rust dependency cache.`);
    setOutput("cache-hit", "false", env);
    return { status: "unavailable", cacheHit: false };
  }

  const sharedKey = validateSharedKey(rawSharedKey);
  const workspace = parseWorkspace(workspaces, cwd);
  const cargoHome = resolveCargoHome(env);
  const platform = resolvePlatform(platformOverride);
  const repository = env.GITHUB_REPOSITORY || "";
  const { envHash, rustVersion, envKeys } = computeEnvHash({ env, cwd: workspace.root, execFile });
  const { lockHash, hashedFiles } = computeLockHash({
    cwd,
    workspaceRoot: workspace.root,
    env,
    execFile,
    logger,
  });

  const prefix = buildPrefix({ platform, sharedKey, envHash });
  const manifestKey = `${prefix}/manifest.json`;

  logger.startGroup("R2 Rust Cache Configuration");
  logger.info(`Bucket: ${r2.bucketName}`);
  logger.info(`Prefix: ${prefix}/`);
  logger.info(`Lock hash: ${lockHash}`);
  logger.info(`Workspace: ${workspace.root} -> ${workspace.target}`);
  logger.info(`CARGO_HOME: ${cargoHome}`);
  logger.info(`Rust: ${rustVersion}`);
  logger.info(`Env keys: ${envKeys.join(", ") || "(none)"}`);
  logger.info(`Hashed files: ${hashedFiles.join(", ") || "(none)"}`);
  logger.endGroup();

  const statePayload = JSON.stringify({
    prefix,
    manifestKey,
    platform,
    sharedKey,
    envHash,
    lockHash,
    workspaceRoot: workspace.root,
    workspaceTarget: workspace.target,
    cargoHome,
    repository,
  });

  const client = new R2Client({
    endpointUrl: r2.endpointUrl,
    bucketName: r2.bucketName,
    accessKeyId: r2.accessKeyId,
    secretAccessKey: r2.secretAccessKey,
    metadataTimeoutMs,
    transferTimeoutMs,
  });

  let manifestResp;
  try {
    manifestResp = await client.getManifest(manifestKey);
  } catch (err) {
    logger.warning(`Could not read manifest from R2 (${err.message}); continuing with cache miss.`);
    if (!lookupOnly) {
      saveState(STATE_KEY, statePayload, env);
    }
    setOutput("cache-hit", "false", env);
    return { status: "manifest-error", cacheHit: false };
  }

  if (!manifestResp.found) {
    logger.info(`No R2 Rust cache manifest found at ${manifestKey}.`);
    if (!lookupOnly) {
      saveState(STATE_KEY, statePayload, env);
    }
    setOutput("cache-hit", "false", env);
    return { status: "miss", cacheHit: false };
  }

  const manifest = parseManifestBuffer(manifestResp.body);
  if (!validateManifest(manifest, { repository, platform, sharedKey, envHash, maxArchiveBytes })) {
    logger.warning("R2 Rust cache manifest failed schema validation; continuing with cache miss.");
    if (!lookupOnly) {
      saveState(STATE_KEY, statePayload, env);
    }
    setOutput("cache-hit", "false", env);
    return { status: "invalid-manifest", cacheHit: false };
  }

  const exactMatch = manifest.lockHash === lockHash;

  if (lookupOnly) {
    if (!exactMatch) {
      logger.info(`Lookup miss: cached lock hash ${manifest.lockHash} != ${lockHash}.`);
      setOutput("cache-hit", "false", env);
      return { status: "lookup-miss", cacheHit: false };
    }
    try {
      const head = await client.headObject(manifest.payloadKey);
      const ok = head.found && head.contentLength === manifest.compressedSizeBytes;
      logger.info(
        ok
          ? `Lookup exact hit: ${manifest.payloadKey} (${manifest.compressedSizeBytes} bytes).`
          : `Lookup payload missing or size mismatch for ${manifest.payloadKey}.`,
      );
      setOutput("cache-hit", ok ? "true" : "false", env);
      return { status: ok ? "lookup-hit" : "lookup-miss", cacheHit: ok };
    } catch (err) {
      logger.warning(`Lookup HEAD failed (${err.message}); reporting cache-hit=false.`);
      setOutput("cache-hit", "false", env);
      return { status: "lookup-error", cacheHit: false };
    }
  }

  const workDir = await fsp.mkdtemp(path.join(resolveTempRoot(env), "r2-rust-cache-restore-"));
  const archivePath = path.join(workDir, `payload.tar.${manifest.compression === "zstd" ? "zst" : "gz"}`);

  try {
    const startMs = Date.now();
    const downloaded = await client.downloadObject(manifest.payloadKey, archivePath, manifest.compressedSizeBytes);
    if (!downloaded.found) {
      logger.warning(`Cache payload ${manifest.payloadKey} not found in R2; continuing with cache miss.`);
      saveState(STATE_KEY, statePayload, env);
      setOutput("cache-hit", "false", env);
      return { status: "payload-missing", cacheHit: false };
    }
    if (downloaded.sizeBytes !== manifest.compressedSizeBytes || downloaded.sha256 !== manifest.sha256) {
      logger.warning("Cache payload integrity verification failed; discarding archive.");
      saveState(STATE_KEY, statePayload, env);
      setOutput("cache-hit", "false", env);
      return { status: "checksum-mismatch", cacheHit: false };
    }

    await extractArchive({
      archivePath,
      codec: manifest.compression,
      cargoHome,
      workspaceTarget: workspace.target,
      tarBin: tarBin || resolveTarBinary(process.platform, env.PATH),
      envPath: env.PATH,
    });

    const elapsedSec = ((Date.now() - startMs) / 1000).toFixed(1);
    const sizeMiB = (downloaded.sizeBytes / (1024 * 1024)).toFixed(1);

    if (exactMatch) {
      logger.info(`Restored exact R2 Rust cache (${sizeMiB} MiB in ${elapsedSec}s, lock=${lockHash}).`);
      setOutput("cache-hit", "true", env);
      return { status: "hit", cacheHit: true };
    }

    logger.info(
      `Restored fallback R2 Rust cache (${sizeMiB} MiB in ${elapsedSec}s, cached lock=${manifest.lockHash}, current=${lockHash}); pruning stale artifacts.`,
    );
    await cleanTargetDir(workspace.target, [], { checkTimestamp: true, nowMs: nowMs() });
    saveState(STATE_KEY, statePayload, env);
    setOutput("cache-hit", "false", env);
    return { status: "fallback-hit", cacheHit: false };
  } catch (err) {
    logger.warning(`Failed to restore R2 Rust cache (${err.message}); continuing with cache miss.`);
    saveState(STATE_KEY, statePayload, env);
    setOutput("cache-hit", "false", env);
    return { status: "restore-failed", cacheHit: false };
  } finally {
    await fsp.rm(workDir, { recursive: true, force: true });
  }
}

async function runSave(options) {
  const {
    saveIf = false,
    r2AccessKeyId = "",
    r2SecretAccessKey = "",
    r2AccountId = "",
    r2BucketName = "",
    endpointUrl,
    env = process.env,
    execFile,
    tarBin,
    compression,
    maxArchiveBytes = DEFAULT_MAX_ARCHIVE_BYTES,
    metadataTimeoutMs,
    transferTimeoutMs,
    nowEpoch = () => Math.floor(Date.now() / 1000),
    logger = createLogger({ env }),
  } = options;

  logger.addMask(r2AccessKeyId);
  logger.addMask(r2SecretAccessKey);

  if (!saveIf) {
    logger.info("save-if is false; skipping R2 Rust cache save.");
    return { status: "save-disabled" };
  }

  const rawState = getState(STATE_KEY, env);
  if (!rawState) {
    logger.info("R2 Rust cache is already up-to-date (or lookup-only); skipping save.");
    return { status: "up-to-date" };
  }

  const r2 = validateR2Config({
    accessKeyId: r2AccessKeyId,
    secretAccessKey: r2SecretAccessKey,
    accountId: r2AccountId,
    bucketName: r2BucketName,
    endpointUrl: env.GITHUB_ACTIONS === "true" ? undefined : endpointUrl,
  });
  if (!r2.configured) {
    logger.info(`R2 credentials unavailable (${r2.reason}); skipping cache save.`);
    return { status: "unavailable" };
  }

  let state;
  try {
    state = JSON.parse(rawState);
  } catch {
    logger.warning("Saved restore state is malformed; skipping cache save.");
    return { status: "invalid-state" };
  }

  const runId = parsePositiveInt(env.GITHUB_RUN_ID, 1);
  const runAttempt = parsePositiveInt(env.GITHUB_RUN_ATTEMPT, 1);
  const commitSha = /^[0-9a-f]{40}$/.test(env.GITHUB_SHA || "") ? env.GITHUB_SHA : "0".repeat(40);
  const client = new R2Client({
    endpointUrl: r2.endpointUrl,
    bucketName: r2.bucketName,
    accessKeyId: r2.accessKeyId,
    secretAccessKey: r2.secretAccessKey,
    metadataTimeoutMs,
    transferTimeoutMs,
  });

  // Re-check current manifest state before cleaning/archiving so concurrent main pushes avoid duplicate uploads.
  let previousKey = null;
  let obsoleteKey = null;
  let manifestCondition = { ifNoneMatch: "*" };

  try {
    const existing = await client.getManifest(state.manifestKey);
    if (existing.found) {
      if (!existing.etag) {
        logger.warning("R2 did not return an ETag for existing manifest; skipping save.");
        return { status: "manifest-unavailable" };
      }
      manifestCondition = { ifMatch: existing.etag };
      const parsed = parseManifestBuffer(existing.body);
      if (
        validateManifest(parsed, {
          repository: state.repository,
          platform: state.platform,
          sharedKey: state.sharedKey,
          envHash: state.envHash,
          maxArchiveBytes,
        })
      ) {
        if (parsed.lockHash === state.lockHash) {
          logger.info(`Another run already published lock hash ${state.lockHash}; skipping duplicate save.`);
          return { status: "already-published" };
        }
        previousKey = parsed.payloadKey;
        obsoleteKey = parsed.previousPayloadKey || null;
      }
    }
  } catch (err) {
    logger.warning(`Could not establish current R2 manifest state (${err.message}); skipping save.`);
    return { status: "manifest-unavailable" };
  }

  const packageInfo = getExternalPackages({
    workspaceRoot: state.workspaceRoot,
    env,
    execFile,
    logger,
  });
  if (!packageInfo.ok) {
    logger.warning(`Skipping R2 Rust cache save because external Cargo packages could not be resolved (${packageInfo.reason}).`);
    return { status: "metadata-failed" };
  }
  const { packages } = packageInfo;
  logger.info(`Cleaning cache directories (${packages.length} external packages retained)...`);
  await cleanTargetDir(state.workspaceTarget, packages);
  await cleanRegistry(state.cargoHome, packages);
  await cleanGit(state.cargoHome, packages);

  const selectedCompression = compression || resolveCompression(env.PATH);
  const workDir = await fsp.mkdtemp(path.join(resolveTempRoot(env), "r2-rust-cache-save-"));
  const archivePath = path.join(workDir, `payload.tar.${selectedCompression.ext}`);

  try {
    const startMs = Date.now();
    const archive = await createArchive({
      cargoHome: state.cargoHome,
      workspaceTarget: state.workspaceTarget,
      outputPath: archivePath,
      maxArchiveBytes,
      tarBin: tarBin || resolveTarBinary(process.platform, env.PATH),
      compression: selectedCompression,
    });
    if (archive.empty) {
      logger.info("No Cargo cache directories exist to save.");
      return { status: "empty" };
    }

    const payloadKey = `${state.prefix}/${state.lockHash}-${runId}-${runAttempt}.tar.${archive.ext}`;
    const putPayload = await client.putObjectFile(payloadKey, archivePath, {
      sizeBytes: archive.compressedSizeBytes,
      sha256: archive.sha256,
      contentType: archive.contentType,
      ifNoneMatch: "*",
    });
    if (putPayload.status === "precondition-failed") {
      logger.info(`Immutable payload ${payloadKey} already exists; skipping manifest update.`);
      return { status: "payload-exists" };
    }

    const newManifest = {
      version: 1,
      repository: state.repository,
      platform: state.platform,
      sharedKey: state.sharedKey,
      envHash: state.envHash,
      lockHash: state.lockHash,
      compression: archive.codec,
      payloadKey,
      previousPayloadKey: previousKey,
      sha256: archive.sha256,
      compressedSizeBytes: archive.compressedSizeBytes,
      createdAtEpoch: nowEpoch(),
      commitSha,
    };
    const manifestBuffer = Buffer.from(`${JSON.stringify(newManifest, null, 2)}\n`, "utf8");

    try {
      const putManifest = await client.putManifest(state.manifestKey, manifestBuffer, manifestCondition);
      if (putManifest.status === "precondition-failed") {
        logger.info("Concurrent writer advanced manifest; pruning our superseded upload.");
        await client.deleteObject(payloadKey).catch((err) => {
          logger.warning(`Failed to prune superseded payload ${payloadKey}: ${err.message}`);
        });
        return { status: "superseded" };
      }
    } catch (err) {
      // A lost response can follow a committed PUT. Confirm via readback before pruning anything.
      let confirmed = false;
      try {
        const readback = await client.getManifest(state.manifestKey);
        confirmed = readback.found && Buffer.compare(readback.body, manifestBuffer) === 0;
      } catch {
        confirmed = false;
      }
      if (!confirmed) {
        logger.warning(`Could not confirm R2 manifest update (${err.message}); preserving uploaded payload.`);
        return { status: "manifest-failed" };
      }
    }

    if (obsoleteKey && obsoleteKey !== payloadKey && obsoleteKey !== previousKey) {
      await client.deleteObject(obsoleteKey).catch((err) => {
        logger.warning(`Failed to prune obsolete cache payload ${obsoleteKey}: ${err.message}`);
      });
    }

    const elapsedSec = ((Date.now() - startMs) / 1000).toFixed(1);
    const sizeMiB = (archive.compressedSizeBytes / (1024 * 1024)).toFixed(1);
    logger.info(`Saved R2 Rust cache (${sizeMiB} MiB in ${elapsedSec}s, key=${payloadKey}).`);
    return { status: "published", payloadKey, manifest: newManifest };
  } catch (err) {
    logger.warning(`Failed to save R2 Rust cache (${err.message}).`);
    return { status: "save-failed" };
  } finally {
    await fsp.rm(workDir, { recursive: true, force: true });
  }
}

module.exports = {
  STATE_KEY,
  DEFAULT_MAX_ARCHIVE_BYTES,
  validateManifest,
  runRestore,
  runSave,
};
