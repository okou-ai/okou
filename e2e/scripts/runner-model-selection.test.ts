import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { readdir, readFile } from "node:fs/promises";
import { join, relative } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

test("deployed E2E tests use Auto or mocked personal subscriptions", async () => {
  const directory = fileURLToPath(new URL("../tests/", import.meta.url));
  const files = await readdir(directory, { recursive: true });
  const testFiles = files.filter((file) => file.endsWith(".bats"));
  assert(testFiles.length > 0, "Expected deployed E2E tests");

  const violations: string[] = [];
  for (const file of testFiles) {
    const path = join(directory, file);
    const source = await readFile(path, "utf8");
    for (const [index, line] of source.split("\n").entries()) {
      for (const [model] of line.matchAll(/\bgpt-[a-z\d][a-z\d.-]*/giu)) {
        if (
          model !== "gpt-6-astra" ||
          !source.includes("runner_e2e_use_mock_codex_profile")
        ) {
          violations.push(
            `${relative(directory, path)}:${index + 1}: ${model}`,
          );
        }
      }
    }
  }

  assert.deepEqual(
    violations,
    [],
    `Use Auto for live platform E2E coverage:\n${violations.join("\n")}`,
  );
});

test("runner behavioral E2E tests select the mock Codex profile", async () => {
  const directory = fileURLToPath(
    new URL("../tests/03-runner/", import.meta.url),
  );
  const liveModelTests = new Set([
    "run-t09-auto-steer.bats",
    "run-t10-auto-pi-smoke.bats",
    "run-t11-auto-billing.bats",
    "run-t24-auto-continuation.bats",
  ]);
  const files = (await readdir(directory)).filter((file) =>
    file.endsWith(".bats"),
  );
  const violations: string[] = [];

  for (const file of files) {
    const source = await readFile(join(directory, file), "utf8");
    // Terminal events settle all pending usage in the organization. Keep the
    // billing case's identity exclusive even when assertions use owned IDs.
    const usesBillingIdentity = source.includes(
      "e2e-api-credentials-runner-real-codex-built-in.json",
    );
    if (usesBillingIdentity !== (file === "run-t11-auto-billing.bats")) {
      violations.push(`${file}: billing requires an exclusive identity`);
    }
    const retries = /^\s*BATS_TEST_RETRIES\s*=/mu.test(source);
    if (liveModelTests.has(file)) {
      // The pinned Bats JUnit formatter can duplicate a retrying case after
      // another case in the same file.
      if (
        !/^BATS_TEST_RETRIES=1$/mu.test(source) ||
        source.match(/^\s*@test\b/gmu)?.length !== 1
      ) {
        violations.push(`${file}: use one live case with one retry per file`);
      }
      continue;
    }
    if (retries) {
      violations.push(`${file}: retries are reserved for live model cases`);
    }
    if (file === "run-t21-claude-runtime-regressions.bats") continue;
    // The control ingress case sends a shell workload directly to the Runner.
    if (file === "run-t27-ephemeral-task.bats") continue;
    if (!/^\s*runner_e2e_use_mock_codex_profile\s*$/m.test(source)) {
      violations.push(`${file}: select the mock Codex profile in setup`);
    }
    if (
      /runner_chat_(?:send|steer)[^\n]*"auto"|^\s*"auto"\s*\\?\s*$/m.test(
        source,
      )
    ) {
      violations.push(`${file}: do not select the real Auto model`);
    }
  }

  assert.deepEqual(violations, []);
});

test("mock Codex start helpers reject missing or incorrect profiles before dispatch", () => {
  const chatHelper = fileURLToPath(
    new URL("../helpers/runner-chat.bash", import.meta.url),
  );
  const apiHelper = fileURLToPath(
    new URL("../helpers/runner-api.bash", import.meta.url),
  );
  const helpers = [
    "runner_e2e_start_mock_shell_chat_run",
    "runner_e2e_start_mock_checkpointed_chat_run",
    "runner_chat_start_mock_codex",
  ];
  const invalidProfiles = [
    { name: "missing profile", profile: "", model: "" },
    { name: "wrong profile", profile: "real-codex", model: "gpt-6-astra" },
    { name: "Auto model", profile: "mock-codex", model: "auto" },
  ];

  for (const helper of helpers) {
    const script = [
      `source "${chatHelper}"`,
      `source "${apiHelper}"`,
      'runner_chat_send() { printf "CHAT_REQUEST:%s\\n" "$3"; }',
      '_runner_chat_execute() { printf "CHAT_REQUEST:%s\\n" "$3"; }',
      `${helper} 'echo hello' 'echo continue'`,
    ].join("\n");

    for (const { name, profile, model } of invalidProfiles) {
      const result = spawnSync("bash", ["-c", script], {
        encoding: "utf8",
        env: {
          ...process.env,
          E2E_RUNNER_PROFILE: profile,
          E2E_MOCK_CODEX_MODEL: model,
        },
      });
      assert.equal(result.status, 1, `${helper}: ${name}: ${result.stderr}`);
      assert.match(result.stderr, /Select the mock Codex profile/);
      assert.doesNotMatch(result.stdout, /CHAT_REQUEST:/);
    }

    const selected = spawnSync("bash", ["-c", script], {
      encoding: "utf8",
      env: {
        ...process.env,
        E2E_RUNNER_PROFILE: "mock-codex",
        E2E_MOCK_CODEX_MODEL: "gpt-6-astra",
      },
    });
    assert.equal(selected.status, 0, `${helper}: ${selected.stderr}`);
    assert.equal(selected.stdout.trim(), "CHAT_REQUEST:gpt-6-astra");
  }
});

test("failed mock profile selection clears the model marker", () => {
  const apiHelper = fileURLToPath(
    new URL("../helpers/runner-api.bash", import.meta.url),
  );
  const script = [
    `source "${apiHelper}"`,
    'jq() { if [[ "$2" == *.apiUrl* ]]; then return 1; fi; printf "synthetic-token\\n"; }',
    "if runner_e2e_use_mock_codex_profile; then exit 42; fi",
    'printf "PROFILE=%s MODEL=%s\\n" "${E2E_RUNNER_PROFILE:-}" "${E2E_MOCK_CODEX_MODEL:-}"',
  ].join("\n");
  const result = spawnSync("bash", ["-c", script], {
    encoding: "utf8",
    env: {
      ...process.env,
      E2E_RUNNER_PROFILE: "mock-codex",
      E2E_MOCK_CODEX_MODEL: "gpt-6-astra",
    },
  });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(result.stdout.trim(), "PROFILE= MODEL=");
});
