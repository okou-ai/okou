import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import {
  copyFileSync,
  mkdirSync,
  mkdtempSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";

test("crate selection needs a working Cargo workspace only for relevant diffs", (t) => {
  const root = mkdtempSync(join(tmpdir(), "okou-crate-changed-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const git = (...args) => execFileSync("git", args, { cwd: root });
  const commit = (file) => {
    writeFileSync(join(root, file), "fixture\n");
    git("add", file);
    git("commit", "--quiet", "-m", file);
  };
  git("init", "--quiet");
  git("config", "user.name", "test");
  git("config", "user.email", "test@example.com");
  git("config", "commit.gpgsign", "false");
  mkdirSync(join(root, "scripts"));
  mkdirSync(join(root, "crates/runner"), { recursive: true });
  const script = join(root, "scripts/crate-changed.sh");
  copyFileSync(new URL("./crate-changed.sh", import.meta.url), script);
  const select = (base) => spawnSync("bash", [script, "runner", base]).status;

  commit("crates/Cargo.toml"); // Deliberately invalid workspace.
  commit("README.md");
  assert.equal(select("HEAD^"), 1);
  assert.equal(select("missing-revision"), 2);

  commit("crates/runner/guest-binaries.json");
  assert.equal(select("HEAD^"), 2);
});
