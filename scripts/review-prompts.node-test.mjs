import assert from "node:assert/strict";
import { execFileSync, spawnSync } from "node:child_process";
import {
  copyFileSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";
import test from "node:test";

const script = fileURLToPath(new URL("./review-prompts.mjs", import.meta.url));

function createRepository(t) {
  const root = mkdtempSync(join(tmpdir(), "okou-review-prompts-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const git = (...args) =>
    execFileSync("git", ["-C", root, ...args], { encoding: "utf8" }).trim();
  git("init", "--quiet");
  mkdirSync(join(root, "scripts"));
  mkdirSync(join(root, "output"));
  copyFileSync(script, join(root, "scripts/review-prompts.mjs"));
  return {
    commit(files) {
      for (const [path, content] of Object.entries(files)) {
        mkdirSync(dirname(join(root, path)), { recursive: true });
        writeFileSync(join(root, path), content);
      }
      git("add", "--all");
      git(
        ...["-c", "user.name=test", "-c", "user.email=test@example.com"],
        ...["-c", "commit.gpgsign=false", "commit", "--quiet", "-m", "test"],
      );
      return git("rev-parse", "HEAD");
    },
    run(...range) {
      return spawnSync(
        process.execPath,
        [join(root, "scripts/review-prompts.mjs"), ...range],
        {
          encoding: "utf8",
          env: { ...process.env, TMPDIR: join(root, "output") },
        },
      );
    },
  };
}

function review(keywords) {
  return `---\ntitle: Example\npaths:\n  - app\nkeywords:\n${keywords}---\n\nCheck the owner.\n`;
}

test("returns the prompt with only the added lines in its paths", (t) => {
  const repository = createRepository(t);
  const base = repository.commit({
    "docs/reviews/example.md": review("  - \\bonRef\\(\n  - '100vh'\n"),
    "docs/reviews/unmatched.md": review("  - never\n"),
    "app/view.ts": "onRef(kept);\nonRef(removed);\nlast();\n",
  });
  const head = repository.commit({
    "app/view.ts": 'onRef(kept);\nlast();\n++ onRef(added);\n"100vh";\n',
    "other/view.ts": "onRef(outside);\n",
  });

  const result = repository.run(base, head);

  assert.equal(result.status, 0, result.stderr);
  const paths = result.stdout.trim().split("\n");
  assert.equal(paths.length, 1);
  const prompt = readFileSync(paths[0], "utf8");
  assert.match(prompt, /Check the owner\./);
  assert.deepEqual(prompt.match(/^ {4}\S.*$/gm), [
    "    app/view.ts:3: ++ onRef(added);",
    '    app/view.ts:4: "100vh";',
  ]);
});

test("fails on a review that could never match instead of skipping it", (t) => {
  const repository = createRepository(t);
  const head = repository.commit({ "docs/reviews/example.md": review("") });

  const result = repository.run(head, head);

  assert.equal(result.status, 1);
  assert.match(result.stderr, /docs\/reviews\/example\.md/);
});

test("every review in the repository is valid", () => {
  const result = spawnSync(process.execPath, [script, "HEAD", "HEAD"], {
    encoding: "utf8",
  });

  assert.equal(result.status, 0, result.stderr);
});

test("Platform reviews catch generic refs and direct promise state without matching ordinary reads", (t) => {
  const repository = createRepository(t);
  const reviews = ["manual-request-state", "on-ref"].map((name) => {
    const path = `docs/reviews/${name}.md`;
    return [path, readFileSync(new URL(`../${path}`, import.meta.url), "utf8")];
  });
  const base = repository.commit(Object.fromEntries(reviews));
  const head = repository.commit({
    "turbo/apps/platform/src/signals/fixture.ts": [
      "const ref$ = onRef<HTMLDivElement, [string]>(mount$);",
      "const tasks$ = state<Promise<Page> | null>(null);",
      "const result$ = state(Promise.resolve(null));",
      "const draft$ = state<Page | Promise<Page> | null>(null);",
      "const page$ = computed(async (get) => get(query$));",
      "const selection$ = state(0);",
    ].join("\n"),
  });
  const result = repository.run(base, head);
  assert.equal(result.status, 0, result.stderr);
  const prompts = result.stdout
    .trim()
    .split("\n")
    .map((path) => readFileSync(path, "utf8"));
  assert.equal(prompts.length, 2);
  const matches = prompts.join("\n").match(/fixture\.ts:\d+:/g);
  assert.deepEqual(matches?.sort(), [
    "fixture.ts:1:",
    "fixture.ts:2:",
    "fixture.ts:3:",
    "fixture.ts:4:",
  ]);
});
