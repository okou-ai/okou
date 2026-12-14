"use strict";

const fsp = require("node:fs/promises");
const path = require("node:path");

const { realpathOrResolve } = require("./config");

const ONE_WEEK_MS = 7 * 24 * 3600 * 1000;

async function pathExists(targetPath) {
  try {
    await fsp.lstat(targetPath);
    return true;
  } catch {
    return false;
  }
}

async function rmEntry(parentDir, dirent) {
  const entryPath = path.join(parentDir, dirent.name);
  try {
    if (dirent.isDirectory()) {
      await fsp.rm(entryPath, { recursive: true, force: true });
    } else {
      await fsp.unlink(entryPath);
    }
  } catch {
    // Best-effort cleanup; ignore already-removed or inaccessible entries.
  }
}

async function rmExcept(dirName, keepPrefix, options = {}) {
  const { checkTimestamp = false, nowMs = Date.now(), maxAgeMs = ONE_WEEK_MS } = options;
  let dir;
  try {
    dir = await fsp.opendir(dirName);
  } catch {
    return;
  }

  for await (const dirent of dir) {
    if (checkTimestamp) {
      try {
        const entryPath = path.join(dirName, dirent.name);
        const stat = await fsp.lstat(entryPath);
        if (nowMs - stat.mtimeMs > maxAgeMs) {
          await rmEntry(dirName, dirent);
        }
      } catch {
        // Ignore entries that disappear during cleanup.
      }
      continue;
    }

    let name = dirent.name;
    // Check exact name first for Cargo's v2 build-dir layout (subdirectory per package),
    // then strip the trailing `-<hash>` suffix used by Cargo's v1 layout.
    if (!keepPrefix.has(name)) {
      const idx = name.lastIndexOf("-");
      if (idx !== -1) {
        name = name.slice(0, idx);
      }
      if (!keepPrefix.has(name)) {
        await rmEntry(dirName, dirent);
      }
    }
  }
}

async function cleanProfileTarget(profileDir, packages, options = {}) {
  const { checkTimestamp = false } = options;

  if (path.basename(profileDir) === "tests") {
    await cleanTargetDir(path.join(profileDir, "target"), packages, options);
    await cleanTargetDir(path.join(profileDir, "trybuild"), packages, options);
    await rmExcept(profileDir, new Set(["target", "trybuild"]), options);
    return;
  }

  await rmExcept(profileDir, new Set(["build", ".fingerprint", "deps"]));

  const keepPkg = new Set();
  const keepDeps = new Set();
  for (const pkg of packages) {
    keepPkg.add(pkg.name);
    for (const targetName of pkg.targets || []) {
      keepPkg.add(targetName.replace(/-/g, "_"));
    }
    for (const rawName of [pkg.name, ...(pkg.targets || [])]) {
      const normalized = rawName.replace(/-/g, "_");
      keepDeps.add(normalized);
      keepDeps.add(`lib${normalized}`);
    }
  }

  await rmExcept(path.join(profileDir, "build"), keepPkg, options);
  await rmExcept(path.join(profileDir, ".fingerprint"), keepPkg, options);
  await rmExcept(path.join(profileDir, "deps"), keepDeps, {
    ...options,
    checkTimestamp,
  });
}

async function cleanTargetDir(targetDir, packages, options = {}) {
  let dir;
  try {
    dir = await fsp.opendir(targetDir);
  } catch {
    return;
  }

  for await (const dirent of dir) {
    if (dirent.isDirectory()) {
      const subDir = path.join(targetDir, dirent.name);
      const isProfile =
        dirent.name === "tests" ||
        (await pathExists(path.join(subDir, "build"))) ||
        (await pathExists(path.join(subDir, ".fingerprint"))) ||
        (await pathExists(path.join(subDir, "deps")));
      try {
        if (isProfile) {
          await cleanProfileTarget(subDir, packages, options);
        } else {
          await cleanTargetDir(subDir, packages, options);
        }
      } catch {
        // Best-effort recursive cleanup.
      }
    } else if (dirent.name !== "CACHEDIR.TAG") {
      await rmEntry(targetDir, dirent);
    }
  }
}

async function cleanRegistryIndexCache(dirName, keepPkg) {
  let dirIsEmpty = true;
  let dir;
  try {
    dir = await fsp.opendir(dirName);
  } catch {
    return true;
  }

  for await (const dirent of dir) {
    if (dirent.isDirectory()) {
      const subEmpty = await cleanRegistryIndexCache(path.join(dirName, dirent.name), keepPkg);
      if (subEmpty) {
        await rmEntry(dirName, dirent);
      } else {
        dirIsEmpty = false;
      }
    } else if (keepPkg.has(dirent.name.toLowerCase())) {
      dirIsEmpty = false;
    } else {
      await rmEntry(dirName, dirent);
    }
  }
  return dirIsEmpty;
}

async function cleanRegistry(cargoHome, packages) {
  for (const credName of ["credentials.toml", "credentials"]) {
    try {
      await fsp.unlink(path.join(cargoHome, credName));
    } catch {
      // Ignore absent credentials files.
    }
  }

  // Cargo sparse index cache paths always use lowercase crate names (RFC 2789).
  const pkgNames = new Set(packages.map((p) => p.name.toLowerCase()));
  const indexRoot = path.join(cargoHome, "registry", "index");
  try {
    const indexDir = await fsp.opendir(indexRoot);
    for await (const dirent of indexDir) {
      if (!dirent.isDirectory()) {
        continue;
      }
      const dirPath = path.join(indexRoot, dirent.name);
      if (await pathExists(path.join(dirPath, ".git"))) {
        await fsp.rm(path.join(dirPath, ".cache"), { recursive: true, force: true });
      } else {
        await cleanRegistryIndexCache(dirPath, pkgNames);
      }
    }
  } catch {
    // Registry index absent.
  }

  // Keep extracted sources only for `-sys` crates whose build scripts rely on mtimes;
  // Cargo re-extracts non-sys crates from `.crate` archives when needed.
  const keepSysSrc = new Set(
    packages.filter((p) => p.name.endsWith("-sys")).map((p) => `${p.name}-${p.version}`),
  );
  const srcRoot = path.join(cargoHome, "registry", "src");
  try {
    const srcDir = await fsp.opendir(srcRoot);
    for await (const hostDirent of srcDir) {
      if (!hostDirent.isDirectory()) {
        continue;
      }
      const hostPath = path.join(srcRoot, hostDirent.name);
      const cratesDir = await fsp.opendir(hostPath);
      for await (const crateDirent of cratesDir) {
        if (crateDirent.isDirectory() && !keepSysSrc.has(crateDirent.name)) {
          await fsp.rm(path.join(hostPath, crateDirent.name), { recursive: true, force: true });
        }
      }
    }
  } catch {
    // Registry src absent.
  }

  const keepCrates = new Set(packages.map((p) => `${p.name}-${p.version}.crate`));
  const cacheRoot = path.join(cargoHome, "registry", "cache");
  try {
    const cacheDir = await fsp.opendir(cacheRoot);
    for await (const hostDirent of cacheDir) {
      if (!hostDirent.isDirectory()) {
        continue;
      }
      const hostPath = path.join(cacheRoot, hostDirent.name);
      const cratesDir = await fsp.opendir(hostPath);
      for await (const crateDirent of cratesDir) {
        if (crateDirent.isFile() && !keepCrates.has(crateDirent.name)) {
          await rmEntry(hostPath, crateDirent);
        }
      }
    }
  } catch {
    // Registry cache absent.
  }
}

async function cleanGit(cargoHome, packages) {
  const coPath = realpathOrResolve(path.join(cargoHome, "git", "checkouts"));
  const dbPath = path.join(cargoHome, "git", "db");
  const repos = new Map();

  for (const pkg of packages) {
    if (!pkg.path) {
      continue;
    }
    const rel = path.relative(coPath, realpathOrResolve(pkg.path));
    if (!rel || rel.startsWith("..") || path.isAbsolute(rel)) {
      continue;
    }
    const segments = rel.split(path.sep);
    if (segments.length < 2) {
      continue;
    }
    const [repo, ref] = segments;
    if (!repos.has(repo)) {
      repos.set(repo, new Set());
    }
    repos.get(repo).add(ref);
  }

  try {
    const dbDir = await fsp.opendir(dbPath);
    for await (const dirent of dbDir) {
      if (!repos.has(dirent.name)) {
        await rmEntry(dbPath, dirent);
      }
    }
  } catch {
    // git db absent.
  }

  try {
    const coDir = await fsp.opendir(coPath);
    for await (const dirent of coDir) {
      const refs = repos.get(dirent.name);
      if (!refs) {
        await rmEntry(coPath, dirent);
        continue;
      }
      if (!dirent.isDirectory()) {
        continue;
      }
      const repoDirPath = path.join(coPath, dirent.name);
      const refsDir = await fsp.opendir(repoDirPath);
      for await (const refDirent of refsDir) {
        if (!refs.has(refDirent.name)) {
          await rmEntry(repoDirPath, refDirent);
        }
      }
    }
  } catch {
    // git checkouts absent.
  }
}

module.exports = {
  ONE_WEEK_MS,
  cleanTargetDir,
  cleanRegistry,
  cleanGit,
};
