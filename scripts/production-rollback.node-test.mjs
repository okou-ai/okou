import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import {
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import test from "node:test";
import { fileURLToPath } from "node:url";

test("rollback checks the API, Runner tag and App against current main", (t) => {
  const cwd = mkdtempSync(join(tmpdir(), "okou-rollback-"));
  t.after(() => rmSync(cwd, { recursive: true, force: true }));
  const git = (...args) =>
    execFileSync("git", args, { cwd, encoding: "utf8" }).trim();
  git("init", "-q", "-b", "main");
  git("config", "user.name", "test");
  git("config", "user.email", "test@example.com");
  git("config", "commit.gpgsign", "false");
  git("remote", "add", "origin", ".");
  mkdirSync(join(cwd, "crates/runner"), { recursive: true });
  mkdirSync(join(cwd, ".github/rollback-floors"), { recursive: true });
  const policy = join(cwd, ".github/rollback-floors/production");
  function release(api, runner) {
    writeFileSync(
      join(cwd, "crates/runner/Cargo.toml"),
      `version = "${runner}"\n`,
    );
    git("add", ".");
    git("commit", "-qm", api, "--allow-empty");
    git("tag", "api-v" + api);
    return git("rev-parse", "HEAD");
  }
  const old = release("1.0.0", "1.0.0");
  git("tag", "runner-rs-v1.0.0");
  const floor = release("2.0.0", "2.0.0");
  git("tag", "runner-rs-v2.0.0");
  writeFileSync(policy, floor + "\n");
  const staleRunner = release("2.1.0", "1.0.0");
  const current = release("2.2.0", "2.0.0");

  // Only the host probe and release service are external to the resolver.
  writeFileSync(join(cwd, "ssh"), "#!/bin/sh\necho x86_64\n", { mode: 0o755 });
  writeFileSync(
    join(cwd, "curl"),
    `#!/bin/sh
cat >/dev/null
echo '{"assets":[{"name":"runner-v2.0.0-x86_64-linux"}]}'
`,
    { mode: 0o755 },
  );
  const output = join(cwd, "output");
  function resolve(target, component = "production") {
    const script = new URL(
      `../.github/scripts/release/resolve-${component}-rollback-target.sh`,
      import.meta.url,
    );
    return spawnSync("bash", [fileURLToPath(script)], {
      cwd,
      encoding: "utf8",
      env: {
        PATH: cwd + ":" + process.env.PATH,
        TARGET_COMMIT: target,
        GITHUB_OUTPUT: output,
        GITHUB_REPOSITORY: "okou-ai/okou",
        GH_TOKEN: "fixture",
        METAL_USER: "test",
        AWS_METAL_RUNNER_HOSTS: "runner.invalid",
        CONFIRMED_COMPATIBLE: "yes",
        APP_VERSION_ID: "00000000-0000-0000-0000-000000000000",
        CLOUDFLARE_ACCOUNT_ID: "0".repeat(32),
        CLOUDFLARE_API_TOKEN: "fixture",
      },
    });
  }
  function reject(result, reason) {
    assert.notEqual(result.status, 0);
    assert.match(result.stderr, reason);
  }
  reject(resolve(old), /API target predates/);
  reject(resolve(old, "app"), /App artifact predates/);
  const artifactPolicy = join(cwd, ".github/rollback-floors/user-artifact-api");
  reject(resolve(current), /Cannot read the UserArtifact API requirement/);
  writeFileSync(artifactPolicy, floor + "\n");
  git("add", artifactPolicy);
  git("commit", "-qm", "require favorite event capture");
  reject(resolve(staleRunner), /Runner release .* predates/);
  assert.throws(() => readFileSync(output), { code: "ENOENT" });
  for (const target of [floor, current]) {
    const result = resolve(target);
    assert.equal(result.status, 0, result.stderr);
    assert.ok(readFileSync(output, "utf8").includes("target_commit=" + target));
  }

  // A newer API can still use the Runner released at the shared floor.
  writeFileSync(artifactPolicy, current + "\n");
  git("commit", "-qam", "require favorite replay");
  reject(resolve(floor), /API target predates UserArtifact/);
  const replay = resolve(current);
  assert.equal(replay.status, 0, replay.stderr);
  writeFileSync(artifactPolicy, "bad revision\n");
  git("commit", "-qam", "invalid favorite requirement");
  reject(resolve(current), /Invalid UserArtifact API requirement/);

  // A historical artifact cannot supply its own more permissive policy.
  writeFileSync(artifactPolicy, current + "\n");
  writeFileSync(policy, "bad revision\n");
  git("commit", "-qam", "invalid current policy");
  reject(resolve(current), /Invalid production rollback floor/);
  git("rm", "-q", ".github/rollback-floors/production");
  git("commit", "-qm", "missing current policy");
  reject(resolve(current), /Cannot read the production rollback floor/);
});
