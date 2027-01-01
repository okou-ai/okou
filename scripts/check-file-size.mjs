import { statSync } from "node:fs";

const BYTES_PER_MIB = 1048576;
const DEFAULT_LIMIT_BYTES = 1048576; // 1 MiB

// Drizzle regenerates one complete schema snapshot per migration. It is
// generated metadata that must never be hand-edited, reformatted or compressed,
// and it grows monotonically with the schema, so it gets its own explicit
// ceiling instead of the ordinary source limit. Only files matching the exact
// generated-snapshot path qualify; `_journal.json` and everything else in that
// directory keep the ordinary limit.
const DEFAULT_SNAPSHOT_LIMIT_BYTES = 4194304; // 4 MiB
const SNAPSHOT_PATH_PATTERN =
  /(?:^|\/)packages\/db\/src\/migrations\/meta\/[0-9]{4}_snapshot\.json$/;

function parseLimitBytes(envName, defaultValue) {
  const raw = process.env[envName];
  if (raw === undefined || raw === "") {
    return defaultValue;
  }
  if (!/^\d+$/.test(raw)) {
    console.error(
      `ERROR: ${envName} must be a non-negative integer (got "${raw}")`,
    );
    process.exit(2);
  }
  const value = Number(raw);
  if (!Number.isSafeInteger(value)) {
    console.error(`ERROR: ${envName} is out of range (got "${raw}")`);
    process.exit(2);
  }
  return value;
}

const limitBytes = parseLimitBytes("FILE_SIZE_LIMIT", DEFAULT_LIMIT_BYTES);
const snapshotLimitBytes = parseLimitBytes(
  "DRIZZLE_SNAPSHOT_FILE_SIZE_LIMIT",
  DEFAULT_SNAPSHOT_LIMIT_BYTES,
);

let failed = false;

for (const file of process.argv.slice(2)) {
  let stat;
  try {
    stat = statSync(file);
  } catch (error) {
    // Match bash `[ ! -f "$file" ]`: skip deleted files and broken symlinks.
    if (
      error &&
      typeof error === "object" &&
      "code" in error &&
      (error.code === "ENOENT" ||
        error.code === "ENOTDIR" ||
        error.code === "ELOOP")
    ) {
      continue;
    }
    throw error;
  }

  if (!stat.isFile()) {
    continue;
  }

  const limit = SNAPSHOT_PATH_PATTERN.test(file)
    ? snapshotLimitBytes
    : limitBytes;

  if (stat.size > limit) {
    const sizeMb = (stat.size / BYTES_PER_MIB).toFixed(2);
    const limitMb = (limit / BYTES_PER_MIB).toFixed(0);
    console.log(`ERROR: ${file} is ${sizeMb}MB (limit: ${limitMb}MB)`);
    failed = true;
  }
}

if (failed) {
  console.log("");
  console.log("Suggestions:");
  console.log("  - Compress images: pngquant, jpegoptim, svgo");
  console.log("  - Use Git LFS for large binary files");
  console.log("  - Override: ALLOW_LARGE_FILES=1 git commit -m '...'");
  process.exit(1);
}
