import { execFileSync, spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { TSESLint } from "@typescript-eslint/utils";
import tseslint from "typescript-eslint";
import { expect, onTestFinished, test } from "vitest";

import { noWaitUntil } from "../rules/no-wait-until.ts";
import { scanWaitUntilSources } from "../wait-until-scan.ts";

const file = "src/entry.ts";
const legacy = 'function send() { waitUntil("notify", publish()); }';
const replacement = legacy.replace("publish()", "other()");
const checker = fileURLToPath(
  new URL("../../../../../scripts/check-wait-until.mts", import.meta.url),
);
const loader = import.meta.resolve("tsx");

async function fixture(activated = true) {
  const repo = mkdtempSync(join(tmpdir(), "wait-until-policy-"));
  onTestFinished(() => rmSync(repo, { recursive: true, force: true }));
  const root = join(repo, "turbo/apps/api");
  mkdirSync(dirname(join(root, file)), { recursive: true });

  function git(...args: string[]): string {
    return execFileSync("git", args, { cwd: repo, encoding: "utf8" }).trim();
  }
  function commit(): string {
    git("add", ".");
    git("commit", "-qm", "Save API fixture");
    return git("rev-parse", "HEAD");
  }
  function write(code: string): void {
    writeFileSync(join(root, file), code);
  }
  function baseline(sites: object): void {
    writeFileSync(
      join(repo, "turbo/wait-until-baseline.json"),
      JSON.stringify({ version: 1, sites }),
    );
  }
  function scan(code: string) {
    return scanWaitUntilSources(root, [file], () => code);
  }

  git("init", "-q");
  git("config", "user.name", "API policy test");
  git("config", "user.email", "api-policy@example.test");
  write(legacy);
  const sites = await scan(legacy);
  if (activated) baseline(sites);
  const base = commit();
  if (!activated) baseline(sites);
  function check(revision = base) {
    return spawnSync(
      process.execPath,
      ["--import", loader, checker, revision],
      {
        cwd: repo,
        encoding: "utf8",
      },
    );
  }
  return { root, write, sites, scan, baseline, check, commit };
}

test("lint consumes each site once and reports stale entries even within a single file", async () => {
  const { root, sites } = await fixture();
  const eslint = new TSESLint.FlatESLint({
    cwd: root,
    overrideConfigFile: true,
    overrideConfig: [
      {
        files: ["**/*.ts"],
        languageOptions: { parser: tseslint.parser },
        plugins: { api: { rules: { "no-wait-until": noWaitUntil } } },
        rules: { "api/no-wait-until": ["error", { root, sites }] },
      },
    ],
  });
  async function messages(code: string, filePath = file) {
    const [result] = await eslint.lintText(code, { filePath });
    return result.messages.map((entry) => entry.message);
  }
  const newCall = noWaitUntil.meta.messages.newCall;
  const stale = expect.stringContaining(sites[file][0]);
  expect(
    await messages(
      "// moved\n" + legacy.replace("publish()", " /* comment */ publish( ),"),
    ),
  ).toEqual([]);
  expect(await messages(legacy, "src/other.ts")).toEqual([newCall]);
  expect(await messages(legacy.replace("send", "moved"))).toEqual([
    stale,
    newCall,
  ]);
  expect(
    await messages(legacy.replace(" }", ' waitUntil("notify", publish()); }')),
  ).toEqual([newCall]);
  expect(await messages("")).toEqual([stale]);
});

test("activation verifies each exemption against the base source", async () => {
  const f = await fixture(false);
  const result = f.check();
  expect(result.status, result.stderr).toBe(0);
  expect(result.stdout).toContain("1 legacy sites");
  f.write(replacement);
  f.baseline(await f.scan(replacement));
  expect(f.check().stderr).toContain("deletion-only");
});

test("only the Web send owner can register its exact publication once", async () => {
  const f = await fixture();
  const host = join(f.root, "src/signals/services/chat-events.command.ts");
  mkdirSync(dirname(host), { recursive: true });
  const call = `webChat.host.waitUntil(runInvocation(() => {
    return set(publishEnqueuedNormalSend$, { ...send, context, requestInput, publishedLease }, signal);
  }, webChat.admit, io.wake))`;
  const code = `const publishPreparedNormalSend$ = command(() => { ${call}; });`;
  writeFileSync(host, code);
  const approved = f.check();
  expect(approved.status, approved.stderr).toBe(0);
  for (const invalid of [
    code.replace(call, `${call}; ${call}`),
    code.replace("publishPreparedNormalSend$", "schedule"),
    code.replace("publishEnqueuedNormalSend$", "other$"),
  ]) {
    writeFileSync(host, invalid);
    expect(f.check().stderr).toContain("Unregistered");
  }
  writeFileSync(host, "");
  f.write(code);
  expect(f.check().stderr).toContain("Unregistered");
});

test("updating both the task and its exemption cannot trade one site for another", async () => {
  const f = await fixture();
  f.write(replacement);
  expect(f.check().stderr).toContain("Unregistered");
  f.baseline(await f.scan(replacement));
  expect(f.check().stderr).toContain("deletion-only");
});

test("inline suppression cannot hide a second use of the same exemption", async () => {
  const f = await fixture();
  f.write(
    legacy.replace(
      " }",
      '\n// eslint-disable-next-line api/no-wait-until\nwaitUntil("notify", publish()); }',
    ),
  );
  expect(f.check().stderr).toContain("repeated waitUntil");
  f.baseline({ [file]: [...f.sites[file], ...f.sites[file]] });
  expect(f.check().stderr).toContain("duplicate waitUntil");
});

test("removing code requires pruning the ledger and retired sites cannot be restored", async () => {
  const f = await fixture();
  rmSync(join(f.root, file));
  expect(f.check().stderr).toContain("Remove obsolete");
  f.baseline({});
  const result = f.check();
  expect(result.status, result.stderr).toBe(0);
  expect(result.stdout).toContain("0 legacy sites");
  const next = f.commit();
  f.write(legacy);
  f.baseline(f.sites);
  expect(f.check(next).stderr).toContain("deletion-only");
});
