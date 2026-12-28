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
import { basename, dirname, join } from "node:path";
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

function platformReviews(names) {
  return Object.fromEntries(
    names.map((name) => {
      const path = `docs/reviews/${name}.md`;
      return [
        path,
        readFileSync(new URL(`../${path}`, import.meta.url), "utf8"),
      ];
    }),
  );
}

test("Popup review finds focus changes and local hosts without flagging ordinary triggers or tests", (t) => {
  const repository = createRepository(t);
  const base = repository.commit(platformReviews(["popup-interactions"]));
  const head = repository.commit({
    "turbo/apps/platform/src/signals/input.ts": [
      "input?.focus({ preventScroll: true });",
      "input.blur();",
      "const active = document.activeElement;",
    ].join("\n"),
    "turbo/apps/platform/src/views/menu.tsx": [
      "<DropdownMenuTrigger render={<Button />} />",
      "<DropdownMenuContent localPortal />",
      "<DialogContent portalContainer={panel} />",
      "<PopoverContent finalFocus={false} />",
    ].join("\n"),
    "turbo/packages/ui/src/popup.tsx": [
      '<div ref={host} className="absolute">',
      '<div className="contents" ref={portalHostRef}>',
      "<div ref={contentRef}>",
    ].join("\n"),
    "turbo/packages/ui/src/__tests__/menu.tsx": "trigger.focus();",
  });
  const result = repository.run(base, head);
  assert.equal(result.status, 0, result.stderr);
  const prompt = readFileSync(result.stdout.trim(), "utf8");
  const lines = prompt.matchAll(/^    \S+\/([^/]+:\d+): /gm);
  assert.deepEqual(
    Array.from(lines, (match) => match[1]),
    [
      "input.ts:1",
      "input.ts:2",
      "menu.tsx:2",
      "menu.tsx:3",
      "menu.tsx:4",
      "popup.tsx:1",
      "popup.tsx:2",
    ],
  );
});

test("Platform reviews catch generic refs and direct promise state without matching ordinary reads", (t) => {
  const repository = createRepository(t);
  const base = repository.commit(
    platformReviews(["manual-request-state", "on-ref"]),
  );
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

test("Platform reviews flag signal factories, reloads and discarded reads in their owning layers", (t) => {
  const repository = createRepository(t);
  const base = repository.commit(
    platformReviews(["signal-factories", "reload-scope", "loadable-hooks"]),
  );
  const head = repository.commit({
    "turbo/apps/platform/src/signals/preview.ts": [
      "function createCardSignals(id) {",
      "  const item$ = computed(get => get(id$));",
      "  return computed(get => get(item$));",
      "}",
      "const cards$ = computed(get => get(items$).map(createCardSignals));",
      "const detail$ = computed(get => {",
      "  get(catalogReload$);",
      "  get(reads.revision$);",
      "  return createCardSignals(get(selected$));",
      "});",
      "const onChange = { onSubscribed: refresh };",
      "const invalidate = { invalidations: [reload$] };",
      "set(reads.reload$);",
      "const results = items.map(item => computed(() => item.name));",
      "const nested$ = computed(() => computed(() => 1));",
    ].join("\n"),
    "turbo/apps/platform/src/views/preview.tsx": [
      "useLoadable<Item>(details$);",
      "useLastResolved(session.copyUrl$);",
      "const item = useGet(item$);",
      "useLoadableSet(save$);",
    ].join("\n"),
    "turbo/apps/platform/src/signals/__tests__/example.ts": "get(reload$);",
  });
  const result = repository.run(base, head);
  assert.equal(result.status, 0, result.stderr);
  const prompts = {};
  for (const path of result.stdout.trim().split("\n")) {
    const lines = readFileSync(path, "utf8").matchAll(/^    \S+:(\d+): /gm);
    prompts[basename(path)] = Array.from(lines, (match) => Number(match[1]));
  }
  assert.deepEqual(prompts, {
    "loadable-hooks.md": [1, 2],
    "reload-scope.md": [7, 8, 11, 12, 13],
    "signal-factories.md": [5, 9, 14, 15],
  });
});
