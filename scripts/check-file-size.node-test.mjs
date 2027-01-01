import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import {
  mkdirSync,
  mkdtempSync,
  rmSync,
  symlinkSync,
  truncateSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

const SCRIPT_PATH = fileURLToPath(
  new URL("./check-file-size.sh", import.meta.url),
);

function setFileSize(filePath, sizeBytes) {
  writeFileSync(filePath, "");
  truncateSync(filePath, sizeBytes);
}

function runCheck(args, options = {}) {
  return spawnSync(SCRIPT_PATH, args, {
    encoding: "utf8",
    ...options,
  });
}

test("enforces 1 MiB ordinary limit and 4 MiB Drizzle snapshot limit", (t) => {
  const root = mkdtempSync(join(tmpdir(), "okou-check-file-size-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));

  const ordinary = join(root, "ordinary.bin");
  const snapshotDir = join(root, "packages/db/src/migrations/meta");
  const snapshot = join(snapshotDir, "0001_snapshot.json");
  const journal = join(snapshotDir, "_journal.json");
  const invalidSnapshot = join(snapshotDir, "001_snapshot.json");
  const extraDigitSnapshot = join(snapshotDir, "00001_snapshot.json");
  mkdirSync(snapshotDir, { recursive: true });

  setFileSize(ordinary, 1048576);
  assert.equal(runCheck([ordinary]).status, 0);

  setFileSize(ordinary, 1048577);
  const ordinaryFail = runCheck([ordinary]);
  assert.equal(ordinaryFail.status, 1);
  assert.match(ordinaryFail.stdout, /ERROR: .*ordinary\.bin is 1\.00MB \(limit: 1MB\)/);

  setFileSize(snapshot, 4194304);
  assert.equal(runCheck([snapshot]).status, 0);
  assert.equal(
    runCheck(["packages/db/src/migrations/meta/0001_snapshot.json"], {
      cwd: root,
    }).status,
    0,
  );

  setFileSize(snapshot, 4194305);
  const snapshotFail = runCheck([snapshot]);
  assert.equal(snapshotFail.status, 1);
  assert.match(snapshotFail.stdout, /limit: 4MB/);

  for (const nonSnapshot of [journal, invalidSnapshot, extraDigitSnapshot]) {
    setFileSize(nonSnapshot, 1048577);
    const res = runCheck([nonSnapshot]);
    assert.equal(res.status, 1, `expected failure for ${nonSnapshot}`);
    assert.match(res.stdout, /limit: 1MB/);
  }
});

test("skips missing files, directories, and broken symlinks while checking valid symlinks and special names", (t) => {
  const root = mkdtempSync(join(tmpdir(), "okou-check-file-size-edge-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));

  const submoduleDir = join(root, "e2e/test/libs/bats");
  mkdirSync(submoduleDir, { recursive: true });
  const brokenLink = join(root, "broken.link");
  symlinkSync(join(root, "does-not-exist"), brokenLink);

  assert.equal(
    runCheck([join(root, "deleted.bin"), submoduleDir, brokenLink]).status,
    0,
  );
  assert.equal(runCheck([]).status, 0);

  const dashFile = join(root, "-leading-dash.bin");
  const spaceFile = join(root, "file with spaces.bin");
  const targetFile = join(root, "real-large.bin");
  const validLink = join(root, "link-to-large.bin");
  setFileSize(dashFile, 1048577);
  setFileSize(spaceFile, 1048577);
  setFileSize(targetFile, 1048577);
  symlinkSync(targetFile, validLink);

  const multiFail = runCheck(
    ["-leading-dash.bin", "file with spaces.bin", "link-to-large.bin"],
    { cwd: root },
  );
  assert.equal(multiFail.status, 1);
  assert.match(multiFail.stdout, /ERROR: -leading-dash\.bin is 1\.00MB/);
  assert.match(multiFail.stdout, /ERROR: file with spaces\.bin is 1\.00MB/);
  assert.match(multiFail.stdout, /ERROR: link-to-large\.bin is 1\.00MB/);

  const override = runCheck([dashFile], {
    env: { ...process.env, ALLOW_LARGE_FILES: "1" },
  });
  assert.equal(override.status, 0);
  assert.match(override.stdout, /ALLOW_LARGE_FILES=1/);

  const customLimit = runCheck([dashFile], {
    env: { ...process.env, FILE_SIZE_LIMIT: "2097152" },
  });
  assert.equal(customLimit.status, 0);
});
