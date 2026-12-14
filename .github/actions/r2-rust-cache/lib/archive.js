"use strict";

const { spawn } = require("node:child_process");
const crypto = require("node:crypto");
const fs = require("node:fs");
const fsp = require("node:fs/promises");
const path = require("node:path");
const { PassThrough, Transform } = require("node:stream");
const { pipeline } = require("node:stream/promises");
const zlib = require("node:zlib");

const ALLOWED_ROOTS = new Set(["registry", "git", "target"]);
const TAR_BLOCK_SIZE = 512;
const ALLOWED_TAR_TYPES = new Set(["0", "\0", "1", "2", "5"]);

function findOnPath(binaryName, envPath = process.env.PATH || "") {
  for (const dir of envPath.split(path.delimiter)) {
    if (!dir) {
      continue;
    }
    const candidate = path.join(dir, binaryName);
    try {
      fs.accessSync(candidate, fs.constants.X_OK);
      return candidate;
    } catch {
      // Continue searching PATH.
    }
  }
  return null;
}

function resolveTarBinary(platform = process.platform, envPath = process.env.PATH || "") {
  if (platform === "darwin") {
    for (const candidate of ["/opt/homebrew/bin/gtar", "/usr/local/bin/gtar"]) {
      try {
        fs.accessSync(candidate, fs.constants.X_OK);
        return candidate;
      } catch {
        // Fall through.
      }
    }
    const gtar = findOnPath("gtar", envPath);
    if (gtar) {
      return gtar;
    }
  }
  return findOnPath("tar", envPath) || "tar";
}

function resolveCompression(envPath = process.env.PATH || "") {
  const zstdBin = findOnPath("zstd", envPath);
  if (zstdBin) {
    return {
      codec: "zstd",
      ext: "zst",
      contentType: "application/zstd",
      zstdBin,
    };
  }
  return {
    codec: "gzip",
    ext: "gz",
    contentType: "application/gzip",
    zstdBin: null,
  };
}

function readTarString(buf, start, end) {
  const slice = buf.subarray(start, end);
  const nul = slice.indexOf(0);
  return (nul === -1 ? slice : slice.subarray(0, nul)).toString("utf8");
}

function parseTarNumber(buf, start, end) {
  const slice = buf.subarray(start, end);
  // GNU base-256 extension for non-negative numbers exceeding 8 GiB / octal range.
  if (slice[0] & 0x80) {
    if (slice[0] !== 0x80) {
      throw new Error("Negative or unsupported base-256 tar numeric field");
    }
    let value = 0n;
    for (let i = 1; i < slice.length; i += 1) {
      value = (value << 8n) | BigInt(slice[i]);
    }
    if (value > BigInt(Number.MAX_SAFE_INTEGER)) {
      throw new Error("Tar numeric field exceeds safe integer range");
    }
    return Number(value);
  }
  const text = readTarString(buf, start, end).trim();
  if (!text) {
    return 0;
  }
  if (!/^[0-7]+$/.test(text)) {
    throw new Error(`Invalid octal tar header field: '${text}'`);
  }
  return Number.parseInt(text, 8);
}

function verifyTarHeaderChecksum(block) {
  const storedText = readTarString(block, 148, 156).trim();
  if (!/^[0-7]+$/.test(storedText)) {
    throw new Error(`Invalid tar header checksum: '${storedText}'`);
  }
  const stored = Number.parseInt(storedText, 8);
  let unsignedSum = 0;
  for (let i = 0; i < TAR_BLOCK_SIZE; i += 1) {
    unsignedSum += i >= 148 && i < 156 ? 0x20 : block[i];
  }
  if (stored !== unsignedSum) {
    throw new Error(`Tar header checksum mismatch: expected ${unsignedSum}, got ${stored}`);
  }
}

function isZeroBlock(block) {
  for (let i = 0; i < block.length; i += 1) {
    if (block[i] !== 0) {
      return false;
    }
  }
  return true;
}

function parsePaxRecords(data) {
  const records = Object.create(null);
  let offset = 0;
  while (offset < data.length) {
    const space = data.indexOf(0x20, offset);
    if (space === -1) {
      throw new Error("Malformed PAX extended header: missing length delimiter");
    }
    const lenText = data.subarray(offset, space).toString("ascii");
    if (!/^[1-9][0-9]*$/.test(lenText)) {
      throw new Error(`Malformed PAX record length: '${lenText}'`);
    }
    const recordLen = Number.parseInt(lenText, 10);
    const end = offset + recordLen;
    if (end > data.length || recordLen < space - offset + 2 || data[end - 1] !== 0x0a) {
      throw new Error("Malformed PAX record boundary");
    }
    const kv = data.subarray(space + 1, end - 1).toString("utf8");
    const eq = kv.indexOf("=");
    if (eq === -1) {
      throw new Error("Malformed PAX record without '='");
    }
    const key = kv.slice(0, eq);
    if ((key === "path" || key === "linkpath" || key === "size") && key in records) {
      throw new Error(`Duplicate PAX record for '${key}'`);
    }
    records[key] = kv.slice(eq + 1);
    offset = end;
  }
  return records;
}

function stripLeadingDotSlash(str) {
  let start = 0;
  while (str.startsWith("./", start)) {
    start += 2;
  }
  return start === 0 ? str : str.slice(start);
}

function stripTrailingSlashes(str) {
  let end = str.length;
  while (end > 0 && str.charCodeAt(end - 1) === 0x2f) {
    end -= 1;
  }
  return end === str.length ? str : str.slice(0, end);
}

function stripTrailingNuls(str) {
  let end = str.length;
  while (end > 0 && str.charCodeAt(end - 1) === 0) {
    end -= 1;
  }
  return end === str.length ? str : str.slice(0, end);
}

function normalizeAndValidateMemberPath(rawPath, allowedRoots) {
  if (!rawPath || rawPath.includes("\0")) {
    throw new Error("Archive contains empty or NUL-bearing member path");
  }
  if (rawPath.startsWith("/")) {
    throw new Error(`Archive contains absolute member path: ${rawPath}`);
  }
  const stripped = stripTrailingSlashes(stripLeadingDotSlash(rawPath));
  if (!stripped || stripped === ".") {
    throw new Error(`Archive contains disallowed root member path: ${rawPath}`);
  }
  const segments = stripped.split("/");
  if (segments.some((seg) => seg === "" || seg === "." || seg === "..")) {
    throw new Error(`Archive contains unsafe path traversal segment: ${rawPath}`);
  }
  const root = segments[0];
  if (!allowedRoots.has(root)) {
    throw new Error(`Archive member escapes allowed cache roots: ${rawPath}`);
  }
  return { normalized: segments.join("/"), root };
}

function validateLinkTarget(entryPath, entryRoot, linkTarget, typeflag, symlinkPaths = null) {
  if (!linkTarget || linkTarget.includes("\0")) {
    throw new Error(`Archive link '${entryPath}' has empty or NUL target`);
  }
  if (linkTarget.startsWith("/")) {
    throw new Error(`Archive link '${entryPath}' has absolute target: ${linkTarget}`);
  }
  if (typeflag === "1") {
    // Hardlink targets are archive-root-relative and must stay strictly inside entryRoot.
    const cleanTarget = stripLeadingDotSlash(linkTarget);
    const segs = cleanTarget.split("/");
    if (segs.some((seg) => seg === "" || seg === "." || seg === "..")) {
      throw new Error(`Archive hardlink '${entryPath}' contains unsafe path: ${linkTarget}`);
    }
    const resolved = segs.join("/");
    if (!resolved.startsWith(`${entryRoot}/`)) {
      throw new Error(`Archive hardlink '${entryPath}' must target a file inside root '${entryRoot}': ${linkTarget}`);
    }
    if (symlinkPaths) {
      for (let i = 1; i <= segs.length; i += 1) {
        const targetPrefix = segs.slice(0, i).join("/");
        if (symlinkPaths.has(targetPrefix)) {
          throw new Error(`Archive hardlink '${entryPath}' references symlink path '${targetPrefix}'`);
        }
      }
    }
    return;
  }
  // Symlink targets are relative to the symlink's parent directory.
  // Disallow '..' after any normal path segment so lexical normalization cannot hide
  // traversal through another symlink (e.g., 'link/../../outside').
  const rawSegs = stripTrailingSlashes(stripLeadingDotSlash(linkTarget)).split("/");
  let seenNonParent = false;
  for (const seg of rawSegs) {
    if (seg === "" || seg === ".") {
      continue;
    }
    if (seg === "..") {
      if (seenNonParent) {
        throw new Error(`Archive symlink '${entryPath}' contains nested parent traversal: ${linkTarget}`);
      }
    } else {
      seenNonParent = true;
    }
  }
  const parent = path.posix.dirname(entryPath);
  const resolved = path.posix.normalize(path.posix.join(parent, linkTarget));
  if (resolved === ".." || resolved.startsWith("../") || resolved.startsWith("/")) {
    throw new Error(`Archive link '${entryPath}' escapes archive root: ${linkTarget}`);
  }
  if (resolved !== entryRoot && !resolved.startsWith(`${entryRoot}/`)) {
    throw new Error(`Archive link '${entryPath}' escapes root '${entryRoot}': ${linkTarget}`);
  }
}

async function validateTarStream(readableStream, allowedRoots = ALLOWED_ROOTS) {
  let state = "header";
  let pending = Buffer.alloc(0);
  let remainingPayload = 0;
  let paddingBytes = 0;
  let specialType = null;
  let specialChunks = [];
  let globalPax = Object.create(null);
  let nextPax = null;
  let gnuLongName = null;
  let gnuLongLink = null;
  const observedRoots = new Set();
  const symlinkPaths = new Set();
  const dirPaths = new Set();
  let entryCount = 0;
  let sawZeroBlock = false;

  function processHeader(block) {
    if (isZeroBlock(block)) {
      if (nextPax !== null || gnuLongName !== null || gnuLongLink !== null) {
        throw new Error("Dangling tar metadata header before end-of-archive block");
      }
      sawZeroBlock = true;
      return;
    }
    if (sawZeroBlock) {
      throw new Error("Unexpected tar data after end-of-archive zero block");
    }

    verifyTarHeaderChecksum(block);

    const typeflag = String.fromCharCode(block[156]);
    const mode = parseTarNumber(block, 100, 108);
    let size = parseTarNumber(block, 124, 136);
    const rawName = readTarString(block, 0, 100);
    const rawLink = readTarString(block, 157, 257);
    // Only POSIX ustar ("ustar\0") stores a path prefix in bytes 345..500;
    // GNU old-gnu ("ustar ") uses that region for atime/ctime/sparse metadata.
    const isPosixUstar = block[262] === 0 && readTarString(block, 257, 262) === "ustar";
    const prefix = isPosixUstar ? readTarString(block, 345, 500) : "";

    if (typeflag === "x" || typeflag === "g" || typeflag === "L" || typeflag === "K") {
      if (typeflag === "x" && (nextPax !== null || gnuLongName !== null || gnuLongLink !== null)) {
        throw new Error("Duplicate or mixed PAX extended header");
      }
      if (typeflag === "L" && (gnuLongName !== null || nextPax !== null)) {
        throw new Error("Duplicate or mixed GNU long name header");
      }
      if (typeflag === "K" && (gnuLongLink !== null || nextPax !== null)) {
        throw new Error("Duplicate or mixed GNU long link header");
      }
      if (typeflag === "g" && (nextPax !== null || gnuLongName !== null || gnuLongLink !== null)) {
        throw new Error("PAX global header interleaved with pending entry metadata");
      }
      if (size > 1024 * 1024) {
        throw new Error(`Oversized tar metadata header (${typeflag}): ${size} bytes`);
      }
      specialType = typeflag;
      specialChunks = [];
      remainingPayload = size;
      paddingBytes = (TAR_BLOCK_SIZE - (size % TAR_BLOCK_SIZE)) % TAR_BLOCK_SIZE;
      state = remainingPayload > 0 ? "special-data" : "padding";
      if (remainingPayload === 0) {
        finishSpecialHeader();
      }
      return;
    }

    const pax = Object.assign(Object.create(null), globalPax, nextPax || {});
    nextPax = null;

    let fullName = prefix ? `${prefix}/${rawName}` : rawName;
    if (gnuLongName !== null) {
      fullName = gnuLongName;
      gnuLongName = null;
    }
    if (typeof pax.path === "string") {
      fullName = pax.path;
    }

    let linkName = rawLink;
    if (gnuLongLink !== null) {
      linkName = gnuLongLink;
      gnuLongLink = null;
    }
    if (typeof pax.linkpath === "string") {
      linkName = pax.linkpath;
    }

    if (pax.size !== undefined) {
      if (typeof pax.size !== "string" || !/^[0-9]+$/.test(pax.size)) {
        throw new Error(`Invalid PAX size field: '${pax.size}'`);
      }
      const parsedSize = Number.parseInt(pax.size, 10);
      if (!Number.isSafeInteger(parsedSize)) {
        throw new Error("PAX size field exceeds safe integer range");
      }
      size = parsedSize;
    }

    if (!ALLOWED_TAR_TYPES.has(typeflag)) {
      throw new Error(`Archive contains disallowed tar entry type '${typeflag}' at '${fullName}'`);
    }
    if ((typeflag === "1" || typeflag === "2" || typeflag === "5") && size !== 0) {
      throw new Error(`Archive entry '${fullName}' of type '${typeflag}' must have zero size, got ${size}`);
    }
    if ((mode & 0o6000) !== 0) {
      throw new Error(`Archive member '${fullName}' sets disallowed setuid/setgid mode bits`);
    }

    const { normalized, root } = normalizeAndValidateMemberPath(fullName, allowedRoots);
    const segments = normalized.split("/");
    if (segments.length === 1 && typeflag !== "5") {
      throw new Error(`Archive root '${normalized}' must be a directory, got type '${typeflag}'`);
    }
    for (let i = 1; i < segments.length; i += 1) {
      const ancestor = segments.slice(0, i).join("/");
      if (symlinkPaths.has(ancestor)) {
        throw new Error(`Archive member '${fullName}' traverses through symlink '${ancestor}'`);
      }
      dirPaths.add(ancestor);
    }
    if (typeflag === "5") {
      if (symlinkPaths.has(normalized)) {
        throw new Error(`Archive directory '${fullName}' conflicts with prior symlink`);
      }
      dirPaths.add(normalized);
    } else if (typeflag === "2") {
      if (dirPaths.has(normalized)) {
        throw new Error(`Archive symlink '${fullName}' conflicts with existing directory path`);
      }
      symlinkPaths.add(normalized);
    }

    observedRoots.add(root);
    entryCount += 1;

    if (typeflag === "1" || typeflag === "2") {
      validateLinkTarget(normalized, root, linkName, typeflag, symlinkPaths);
    }

    remainingPayload = size;
    paddingBytes = (TAR_BLOCK_SIZE - (size % TAR_BLOCK_SIZE)) % TAR_BLOCK_SIZE;
    if (remainingPayload > 0) {
      state = "skip-data";
    } else if (paddingBytes > 0) {
      state = "padding";
    } else {
      state = "header";
    }
  }

  function finishSpecialHeader() {
    const raw = Buffer.concat(specialChunks);
    specialChunks = [];
    const type = specialType;
    specialType = null;
    if (type === "x") {
      nextPax = parsePaxRecords(raw);
    } else if (type === "g") {
      const records = parsePaxRecords(raw);
      if ("path" in records || "linkpath" in records || "size" in records) {
        throw new Error("PAX global header must not override path, linkpath, or size");
      }
      globalPax = Object.assign(Object.create(null), globalPax, records);
    } else if (type === "L") {
      gnuLongName = stripTrailingNuls(raw.toString("utf8"));
    } else if (type === "K") {
      gnuLongLink = stripTrailingNuls(raw.toString("utf8"));
    }
    state = paddingBytes > 0 ? "padding" : "header";
  }

  for await (const chunk of readableStream) {
    let offset = 0;
    while (offset < chunk.length) {
      if (state === "header") {
        if (pending.length === 0 && chunk.length - offset >= TAR_BLOCK_SIZE) {
          processHeader(chunk.subarray(offset, offset + TAR_BLOCK_SIZE));
          offset += TAR_BLOCK_SIZE;
        } else {
          const needed = TAR_BLOCK_SIZE - pending.length;
          const take = Math.min(needed, chunk.length - offset);
          pending = Buffer.concat([pending, chunk.subarray(offset, offset + take)]);
          offset += take;
          if (pending.length === TAR_BLOCK_SIZE) {
            const block = pending;
            pending = Buffer.alloc(0);
            processHeader(block);
          }
        }
      } else if (state === "skip-data") {
        const take = Math.min(remainingPayload, chunk.length - offset);
        remainingPayload -= take;
        offset += take;
        if (remainingPayload === 0) {
          state = paddingBytes > 0 ? "padding" : "header";
        }
      } else if (state === "special-data") {
        const take = Math.min(remainingPayload, chunk.length - offset);
        specialChunks.push(Buffer.from(chunk.subarray(offset, offset + take)));
        remainingPayload -= take;
        offset += take;
        if (remainingPayload === 0) {
          finishSpecialHeader();
        }
      } else if (state === "padding") {
        const take = Math.min(paddingBytes, chunk.length - offset);
        paddingBytes -= take;
        offset += take;
        if (paddingBytes === 0) {
          state = "header";
        }
      }
    }
  }

  if (state !== "header" || pending.length !== 0 || nextPax !== null || gnuLongName !== null || gnuLongLink !== null) {
    throw new Error("Truncated tar archive");
  }
  if (entryCount === 0) {
    throw new Error("Archive contains no cache entries");
  }
  return { roots: observedRoots, entryCount };
}

function waitForProcess(child, label) {
  return new Promise((resolve, reject) => {
    let stderr = "";
    if (child.stderr) {
      child.stderr.on("data", (chunk) => {
        if (stderr.length < 4096) {
          stderr += chunk.toString("utf8");
        }
      });
    }
    child.on("error", (err) => {
      reject(new Error(`${label} failed to spawn: ${err.message}`));
    });
    child.on("close", (code, signal) => {
      if (code === 0) {
        resolve();
      } else {
        const detail = stderr.trim() ? `: ${stderr.trim()}` : "";
        reject(new Error(`${label} exited with ${signal ? `signal ${signal}` : `code ${code}`}${detail}`));
      }
    });
  });
}

function openDecompressStream(archivePath, codec, envPath = process.env.PATH || "") {
  if (codec === "zstd") {
    const zstdBin = findOnPath("zstd", envPath);
    if (!zstdBin) {
      throw new Error("zstd binary is required to decompress zstd cache archive");
    }
    const child = spawn(zstdBin, ["-q", "-d", "-c", archivePath], {
      stdio: ["ignore", "pipe", "pipe"],
      shell: false,
    });
    return {
      stream: child.stdout,
      done: waitForProcess(child, "zstd decompress"),
      abort: () => child.kill("SIGTERM"),
    };
  }
  if (codec === "gzip") {
    const fileStream = fs.createReadStream(archivePath);
    const gunzip = zlib.createGunzip();
    const out = new PassThrough();
    const done = pipeline(fileStream, gunzip, out);
    return {
      stream: out,
      done,
      abort: () => {
        fileStream.destroy();
        gunzip.destroy();
      },
    };
  }
  throw new Error(`Unsupported archive compression codec: ${codec}`);
}

function isDir(dirPath) {
  try {
    return fs.statSync(dirPath).isDirectory();
  } catch {
    return false;
  }
}

async function createArchive({
  cargoHome,
  workspaceTarget,
  outputPath,
  maxArchiveBytes,
  tarBin = resolveTarBinary(),
  compression = resolveCompression(),
}) {
  const tarArgs = ["-cf", "-"];
  const roots = [];

  if (isDir(path.join(cargoHome, "registry"))) {
    tarArgs.push("-C", cargoHome, "registry");
    roots.push("registry");
  }
  if (isDir(path.join(cargoHome, "git"))) {
    tarArgs.push("-C", cargoHome, "git");
    roots.push("git");
  }
  if (isDir(workspaceTarget)) {
    const targetBasename = path.basename(workspaceTarget);
    if (targetBasename !== "target") {
      throw new Error(`Workspace target directory basename must be 'target', got '${targetBasename}'`);
    }
    tarArgs.push("-C", path.dirname(workspaceTarget), targetBasename);
    roots.push(targetBasename);
  }

  if (roots.length === 0) {
    return { empty: true };
  }

  if (compression.codec !== "zstd" && compression.codec !== "gzip") {
    throw new Error(`Unsupported compression codec: ${compression.codec}`);
  }

  const hash = crypto.createHash("sha256");
  let compressedSizeBytes = 0;

  const meter = new Transform({
    transform(chunk, _enc, cb) {
      compressedSizeBytes += chunk.length;
      if (maxArchiveBytes && compressedSizeBytes > maxArchiveBytes) {
        cb(new Error(`Archive exceeded maximum allowed size (${maxArchiveBytes} bytes)`));
        return;
      }
      hash.update(chunk);
      cb(null, chunk);
    },
  });

  const tarChild = spawn(tarBin, tarArgs, {
    stdio: ["ignore", "pipe", "pipe"],
    shell: false,
    env: { ...process.env, COPYFILE_DISABLE: "1" },
  });
  const tarDone = waitForProcess(tarChild, "tar create");

  let compressorChild = null;
  let compressorDone = Promise.resolve();
  try {
    const outStream = fs.createWriteStream(outputPath);
    if (compression.codec === "zstd") {
      compressorChild = spawn(compression.zstdBin, ["-q", "-3", "-T0", "-c"], {
        stdio: ["pipe", "pipe", "pipe"],
        shell: false,
      });
      compressorDone = waitForProcess(compressorChild, "zstd compress");
      await Promise.all([
        pipeline(tarChild.stdout, compressorChild.stdin),
        pipeline(compressorChild.stdout, meter, outStream),
        tarDone,
        compressorDone,
      ]);
    } else {
      const gzip = zlib.createGzip({ level: 3 });
      await Promise.all([pipeline(tarChild.stdout, gzip, meter, outStream), tarDone]);
    }
  } catch (err) {
    tarChild.kill("SIGTERM");
    if (compressorChild) {
      compressorChild.kill("SIGTERM");
    }
    await Promise.allSettled([tarDone, compressorDone]);
    await fsp.rm(outputPath, { force: true });
    throw err;
  }

  return {
    empty: false,
    compressedSizeBytes,
    sha256: hash.digest("hex"),
    codec: compression.codec,
    ext: compression.ext,
    contentType: compression.contentType,
    roots,
  };
}

async function runTarExtract({ archivePath, codec, destDir, members, tarBin, envPath }) {
  const decomp = openDecompressStream(archivePath, codec, envPath);
  const tarArgs = ["--no-same-owner", "-xf", "-", "-C", destDir, ...members];
  const tarChild = spawn(tarBin, tarArgs, {
    stdio: ["pipe", "ignore", "pipe"],
    shell: false,
  });
  const tarDone = waitForProcess(tarChild, "tar extract");

  let stdinClosed = false;
  const feedDone = new Promise((resolve, reject) => {
    let settled = false;
    const finish = () => {
      if (!settled) {
        settled = true;
        resolve();
      }
    };
    const fail = (err) => {
      if (!settled) {
        settled = true;
        reject(err);
      }
    };
    const onStdinCloseOrEpipe = () => {
      if (stdinClosed) return;
      stdinClosed = true;
      decomp.stream.unpipe(tarChild.stdin);
      // Drain trailing decompressed bytes so zstd/gunzip exits cleanly (code 0)
      // when tar stops reading right after the two end-of-archive zero blocks.
      decomp.stream.resume();
    };

    tarChild.stdin.on("error", (err) => {
      if (err && (err.code === "EPIPE" || err.code === "ERR_STREAM_DESTROYED")) {
        onStdinCloseOrEpipe();
      } else {
        fail(err);
      }
    });
    tarChild.stdin.on("close", onStdinCloseOrEpipe);
    decomp.stream.on("error", (err) => {
      fail(err);
    });
    decomp.stream.on("end", () => {
      if (!stdinClosed && !tarChild.stdin.destroyed) {
        tarChild.stdin.end();
      }
      finish();
    });
    decomp.stream.on("close", finish);
    decomp.stream.pipe(tarChild.stdin);
  });

  try {
    await Promise.all([feedDone, decomp.done, tarDone]);
  } catch (err) {
    decomp.abort();
    tarChild.kill("SIGTERM");
    await Promise.allSettled([feedDone, decomp.done, tarDone]);
    throw err;
  }
}

async function replaceDirectoryAtomically(stagedPath, destPath, renameFn = fsp.rename) {
  const backupPath = path.join(
    path.dirname(destPath),
    `.${path.basename(destPath)}.r2-rust-cache-backup-${process.pid}-${crypto.randomBytes(6).toString("hex")}`,
  );
  let hasBackup = false;
  try {
    await renameFn(destPath, backupPath);
    hasBackup = true;
  } catch (err) {
    if (!err || err.code !== "ENOENT") {
      throw err;
    }
  }

  try {
    await renameFn(stagedPath, destPath);
  } catch (err) {
    if (hasBackup) {
      try {
        await renameFn(backupPath, destPath);
      } catch {
        // Best-effort rollback; preserve original rename error.
      }
    }
    throw err;
  }

  if (hasBackup) {
    await fsp.rm(backupPath, { recursive: true, force: true });
  }
}

async function extractArchive({
  archivePath,
  codec,
  cargoHome,
  workspaceTarget,
  tarBin = resolveTarBinary(),
  envPath = process.env.PATH || "",
  renameFn = fsp.rename,
}) {
  // Pass 1: stream-validate every tar header before touching the target filesystem.
  const validatorDecomp = openDecompressStream(archivePath, codec, envPath);
  let validated;
  try {
    const [result] = await Promise.all([
      validateTarStream(validatorDecomp.stream, ALLOWED_ROOTS),
      validatorDecomp.done,
    ]);
    validated = result;
  } catch (err) {
    validatorDecomp.abort();
    await Promise.allSettled([validatorDecomp.done]);
    throw err;
  }

  const targetParent = path.dirname(workspaceTarget);
  await fsp.mkdir(cargoHome, { recursive: true });
  await fsp.mkdir(targetParent, { recursive: true });

  const cargoDev = (await fsp.stat(cargoHome)).dev;
  const targetDev = (await fsp.stat(targetParent)).dev;
  const hasRegistry = validated.roots.has("registry");
  const hasGit = validated.roots.has("git");
  const hasTarget = validated.roots.has("target");

  const stageDirs = [];
  async function extractCargoMembers({ includeRegistry, includeGit }) {
    const members = [];
    if (includeRegistry) members.push("registry");
    if (includeGit) members.push("git");
    if (members.length === 0) {
      return;
    }
    const cargoStage = await fsp.mkdtemp(path.join(cargoHome, ".r2-rust-cache-stage-"));
    stageDirs.push(cargoStage);
    await runTarExtract({
      archivePath,
      codec,
      destDir: cargoStage,
      members,
      tarBin,
      envPath,
    });
    if (includeRegistry) {
      await replaceDirectoryAtomically(path.join(cargoStage, "registry"), path.join(cargoHome, "registry"), renameFn);
    }
    if (includeGit) {
      await replaceDirectoryAtomically(path.join(cargoStage, "git"), path.join(cargoHome, "git"), renameFn);
    }
  }

  try {
    if (cargoDev === targetDev) {
      const stageDir = await fsp.mkdtemp(path.join(targetParent, ".r2-rust-cache-stage-"));
      stageDirs.push(stageDir);
      const members = [];
      if (hasRegistry) members.push("registry");
      if (hasGit) members.push("git");
      if (hasTarget) members.push("target");
      await runTarExtract({ archivePath, codec, destDir: stageDir, members, tarBin, envPath });

      if (hasTarget) {
        await replaceDirectoryAtomically(path.join(stageDir, "target"), workspaceTarget, renameFn);
      }
      let registryDone = !hasRegistry;
      let gitDone = !hasGit;
      try {
        if (hasRegistry) {
          await replaceDirectoryAtomically(path.join(stageDir, "registry"), path.join(cargoHome, "registry"), renameFn);
          registryDone = true;
        }
        if (hasGit) {
          await replaceDirectoryAtomically(path.join(stageDir, "git"), path.join(cargoHome, "git"), renameFn);
          gitDone = true;
        }
      } catch (err) {
        if (err && err.code === "EXDEV") {
          // Separate bind mounts can share st_dev on Linux containers; re-stage inside cargoHome.
          await extractCargoMembers({ includeRegistry: !registryDone, includeGit: !gitDone });
        } else {
          throw err;
        }
      }
    } else {
      // Stage on each destination's own mount so rename() is O(1) and preserves Cargo mtimes.
      if (hasTarget) {
        const targetStage = await fsp.mkdtemp(path.join(targetParent, ".r2-rust-cache-stage-"));
        stageDirs.push(targetStage);
        await runTarExtract({
          archivePath,
          codec,
          destDir: targetStage,
          members: ["target"],
          tarBin,
          envPath,
        });
        await replaceDirectoryAtomically(path.join(targetStage, "target"), workspaceTarget, renameFn);
      }
      await extractCargoMembers({ includeRegistry: hasRegistry, includeGit: hasGit });
    }
  } finally {
    for (const dir of stageDirs) {
      await fsp.rm(dir, { recursive: true, force: true });
    }
  }

  return validated;
}

module.exports = {
  ALLOWED_ROOTS,
  resolveTarBinary,
  resolveCompression,
  validateTarStream,
  replaceDirectoryAtomically,
  createArchive,
  extractArchive,
};
