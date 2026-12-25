import { execFile } from "node:child_process";
import { mkdir, mkdtemp, rm, writeFile } from "node:fs/promises";
import { availableParallelism, tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { fileURLToPath } from "node:url";

import { TSESLint } from "@typescript-eslint/utils";
import { afterAll, expect, test } from "vitest";

import {
  createTransactionBaseline,
  legacyTransactionComment,
  transactionBaselinePath,
} from "../transaction-policy.ts";
import { scanTransactionSources } from "../transaction-scan.ts";

interface ProcessResult {
  readonly status: number;
  readonly stdout: string;
  readonly stderr: string;
}

interface Fixture {
  readonly root: string;
  write(file: string, code: string): Promise<void>;
  git(args: readonly string[]): Promise<string>;
  check(
    revision?: string,
    options?: { readonly useTsxLoader?: boolean },
  ): Promise<ProcessResult>;
  readonly baseline: ReturnType<typeof createTransactionBaseline>;
  readonly marked: string;
}

const codeFile = "turbo/apps/api/src/example.ts";
const legacyCode =
  "export async function example() {\n  await db.transaction(async tx => tx.insert(items));\n}\n";
const checker = fileURLToPath(
  new URL("../../../../../scripts/check-db-transactions.mts", import.meta.url),
);
const loader = import.meta.resolve("tsx");

let compileCacheDirPromise: Promise<string> | undefined;
function getCompileCacheDir(): Promise<string> {
  compileCacheDirPromise ??= mkdtemp(
    join(tmpdir(), "transaction-policy-cache-"),
  );
  return compileCacheDirPromise;
}

afterAll(async () => {
  if (compileCacheDirPromise) {
    await rm(await compileCacheDirPromise, { recursive: true, force: true });
  }
});

let defaultBaselinePromise:
  Promise<ReturnType<typeof createTransactionBaseline>> | undefined;

function getDefaultBaseline(): Promise<
  ReturnType<typeof createTransactionBaseline>
> {
  defaultBaselinePromise ??= (async () => {
    const root = await mkdtemp(join(tmpdir(), "transaction-policy-scan-"));
    try {
      const scanned = await scanTransactionSources(
        [{ file: codeFile, code: legacyCode }],
        root,
      );
      return createTransactionBaseline(scanned.map(({ site }) => site));
    } finally {
      await rm(root, { recursive: true, force: true });
    }
  })();
  return defaultBaselinePromise;
}

const maxConcurrentCli = Math.max(1, Math.min(availableParallelism(), 4));
let activeCli = 0;
const waitingCli: (() => void)[] = [];

async function withCliSlot<T>(run: () => Promise<T>): Promise<T> {
  if (activeCli >= maxConcurrentCli) {
    await new Promise<void>((resolve) => {
      waitingCli.push(resolve);
    });
  }
  activeCli += 1;
  try {
    return await run();
  } finally {
    activeCli -= 1;
    waitingCli.shift()?.();
  }
}

function execProcess(
  file: string,
  args: readonly string[],
  options: { cwd: string; env?: NodeJS.ProcessEnv },
): Promise<ProcessResult> {
  return new Promise((resolve, reject) => {
    execFile(
      file,
      args,
      { cwd: options.cwd, env: options.env, encoding: "utf8" },
      (error, stdout, stderr) => {
        if (!error) {
          resolve({ status: 0, stdout, stderr });
          return;
        }
        if (typeof error.code === "number") {
          resolve({ status: error.code, stdout, stderr });
          return;
        }
        reject(error);
      },
    );
  });
}

async function withFixture<T>(
  run: (f: Fixture) => Promise<T>,
  enforced = true,
): Promise<T> {
  const root = await mkdtemp(join(tmpdir(), "transaction-policy-"));
  try {
    async function write(file: string, code: string): Promise<void> {
      await mkdir(dirname(join(root, file)), { recursive: true });
      await writeFile(join(root, file), code);
    }
    async function git(args: readonly string[]): Promise<string> {
      const result = await execProcess("git", args, { cwd: root });
      if (result.status !== 0) {
        throw new Error(
          `git ${args.join(" ")} failed (${result.status}): ${result.stderr}`,
        );
      }
      return result.stdout;
    }
    await git(["init", "-q"]);
    await git(["config", "user.email", "transaction-policy@example.test"]);
    await git(["config", "user.name", "Transaction policy test"]);
    const baseline = await getDefaultBaseline();
    const marked = legacyCode.replace(
      "  await",
      `  ${legacyTransactionComment("TX-0001")}\n  await`,
    );
    await write(codeFile, enforced ? marked : legacyCode);
    if (enforced)
      await write(transactionBaselinePath, JSON.stringify(baseline));
    await git(["add", "."]);
    await git(["commit", "-qm", "initial transaction source"]);
    const base = (await git(["rev-parse", "HEAD"])).trim();
    if (!enforced) {
      await write(codeFile, marked);
      await write(transactionBaselinePath, JSON.stringify(baseline));
    }
    async function check(
      revision = base,
      options?: { readonly useTsxLoader?: boolean },
    ): Promise<ProcessResult> {
      const cacheDir = await getCompileCacheDir();
      const args = options?.useTsxLoader
        ? ["--import", loader, checker, revision]
        : [checker, revision];
      return withCliSlot(() =>
        execProcess(process.execPath, args, {
          cwd: root,
          env: { ...process.env, NODE_COMPILE_CACHE: cacheDir },
        }),
      );
    }
    return await run({ root, write, git, check, baseline, marked });
  } finally {
    await rm(root, { recursive: true, force: true });
  }
}

test("the CLI permits deployment migration atomicity outside the application inventory", async () => {
  await withFixture(async (f) => {
    await f.write(
      "turbo/packages/db/scripts/migration-runner.ts",
      "export async function applyPendingMigrations(sql) { await sql.begin(work); }",
    );
    const result = await f.check(undefined, { useTsxLoader: true });
    expect(result.status, result.stderr).toBe(0);
    expect(result.stdout).toContain("1 legacy sites");
  });
});

test("the CLI accepts registered legacy transactions after formatting-only edits", async () => {
  await withFixture(async (f) => {
    await f.write(
      codeFile,
      `// moved down without changing ownership\n\n${f.marked.replace("async tx => tx.insert(items)", "async (tx) => { /* unchanged */ return tx.insert(items); }")}`,
    );
    const result = await f.check();
    expect(result.status, result.stderr).toBe(0);
    expect(result.stdout).toContain("1 legacy sites");
  });
});

test.concurrent.each([true, false])(
  "existing callback edits are allowed with enforcement already active: %s",
  async (enforced) => {
    await withFixture(async (f) => {
      await f.write(
        codeFile,
        f.marked.replace("tx.insert(items)", "tx.delete(items)"),
      );
      const result = await f.check();
      expect(result.status, result.stderr).toBe(0);
    }, enforced);
  },
);

test.concurrent(
  "activation follows the supplied base without a pinned main revision",
  async () => {
    await withFixture(async (f) => {
      await f.write(
        codeFile,
        legacyCode.replace("tx.insert(items)", "tx.delete(items)"),
      );
      await f.git(["add", codeFile]);
      await f.git([
        "commit",
        "-qm",
        "change existing transaction before activation",
      ]);
      const base = (await f.git(["rev-parse", "HEAD"])).trim();
      await f.write(
        codeFile,
        f.marked.replace("tx.insert(items)", "tx.delete(items)"),
      );
      const result = await f.check(base);
      expect(result.status, result.stderr).toBe(0);
    }, false);
  },
);

test.concurrent(
  "activation cannot register an additional transaction in an existing owner",
  async () => {
    await withFixture(async (f) => {
      await f.write(
        codeFile,
        f.marked.replace(
          "tx.insert(items));",
          `tx.insert(items));\n  ${legacyTransactionComment("TX-0002")}\n  await db.transaction(work);`,
        ),
      );
      await f.write(
        transactionBaselinePath,
        JSON.stringify({
          ...f.baseline,
          sites: [
            ...f.baseline.sites,
            { ...f.baseline.sites[0], id: "TX-0002" },
          ],
        }),
      );
      const result = await f.check();
      expect(result.status).not.toBe(0);
      expect(result.stderr).toContain("initial legacy inventory exceeds");
    }, false);
  },
);

test.concurrent(
  "a missing enforced inventory cannot reactivate bootstrap",
  async () => {
    await withFixture(async (f) => {
      await f.write(
        "turbo/scripts/check-db-transactions.mts",
        "export const active = true;",
      );
      await f.git(["add", "turbo/scripts/check-db-transactions.mts"]);
      await f.git([
        "commit",
        "-qm",
        "enforcement without its required inventory",
      ]);
      const result = await f.check((await f.git(["rev-parse", "HEAD"])).trim());
      expect(result.status).not.toBe(0);
      expect(result.stderr).toContain(
        "bootstrap cannot be reused after activation",
      );
    }, false);
  },
);

test.concurrent.each([
  {
    name: "a new transaction",
    change: (code: string) =>
      `${code}\nasync function added() { await db.transaction(work); }`,
  },
  {
    name: "a copied legacy marker",
    change: (code: string) => `${code}\n${code.replace("example", "added")}`,
  },
  {
    name: "a made-up ID",
    change: (code: string) => code.replace("TX-0001", "TX-9999"),
  },
  {
    name: "a new nested transaction",
    change: (code: string) =>
      code.replace("tx.insert(items)", "tx.transaction(work)"),
  },
  {
    name: "renamed ownership",
    change: (code: string) => code.replace("example", "added"),
  },
  {
    name: "file-wide disable",
    change: (code: string) =>
      code.replace("eslint-disable-next-line", "eslint-disable"),
  },
  {
    name: "disable-all",
    change: (code: string) =>
      code.replace(
        "eslint-disable-next-line api/no-db-transaction",
        "eslint-disable-next-line",
      ),
  },
  {
    name: "extra disabled rules",
    change: (code: string) =>
      code.replace(
        "api/no-db-transaction --",
        "api/no-db-transaction, api/db-transaction-exemptions --",
      ),
  },
])(
  "the CLI rejects $name even though inline disables exist",
  async ({ change }) => {
    await withFixture(async (f) => {
      await f.write(codeFile, change(f.marked));
      expect((await f.check()).status).not.toBe(0);
    });
  },
);

test.concurrent.each(["ts", "tsx", "mts", "cts", "js", "jsx", "mjs", "cjs"])(
  "the CLI rejects new transactions in untracked .%s source files",
  async (extension) => {
    await withFixture(async (f) => {
      await f.write(
        `turbo/apps/api/scripts/added.${extension}`,
        "export const result = db.transaction(work);",
      );
      const result = await f.check();
      expect(result.status).not.toBe(0);
      expect(result.stderr).toContain(
        "a new database transaction requires a necessary billing exception",
      );
    });
  },
);

test.concurrent.each(["rewrite", "enlarge"] as const)(
  "PR edits cannot %s the base/main inventory",
  async (change) => {
    await withFixture(async (f) => {
      await f.write(
        transactionBaselinePath,
        JSON.stringify({
          ...f.baseline,
          sites:
            change === "rewrite"
              ? [{ ...f.baseline.sites[0], owner: "anotherOwner" }]
              : [
                  ...f.baseline.sites,
                  { ...f.baseline.sites[0], id: "TX-0002" },
                ],
        }),
      );
      const result = await f.check();
      expect(result.status).not.toBe(0);
      expect(result.stderr).toContain("deletion-only");
    });
  },
);

test.concurrent.each([true, false])(
  "deletion requires removing its marker and inventory entry: entry removed %s",
  async (entryRemoved) => {
    await withFixture(async (f) => {
      await f.write(codeFile, "export const result = 1;");
      if (entryRemoved) {
        await f.write(
          transactionBaselinePath,
          JSON.stringify({ ...f.baseline, sites: [] }),
        );
      }
      const result = await f.check();
      if (entryRemoved) {
        expect(result.status, result.stderr).toBe(0);
        expect(result.stderr).toBe("");
        expect(result.stdout).toContain("0 legacy sites");
      } else {
        expect(result.status).not.toBe(0);
        expect(result.stderr).toContain("unused legacy inventory entry");
      }
    });
  },
);

test.concurrent(
  "a legacy ID deleted from main cannot be resurrected",
  async () => {
    await withFixture(async (f) => {
      await f.write(codeFile, "export const result = 1;");
      await f.write(
        transactionBaselinePath,
        JSON.stringify({ ...f.baseline, sites: [] }),
      );
      await f.git(["add", "."]);
      await f.git(["commit", "-qm", "remove legacy transaction"]);
      const newBase = (await f.git(["rev-parse", "HEAD"])).trim();
      await f.write(codeFile, f.marked);
      await f.write(transactionBaselinePath, JSON.stringify(f.baseline));
      const result = await f.check(newBase);
      expect(result.status).not.toBe(0);
      expect(result.stderr).toContain("deletion-only");
    });
  },
);

test.concurrent(
  "suppression cannot hide the exemption validator from the CI scan",
  async () => {
    await withFixture(async (f) => {
      await f.write(
        codeFile,
        `/* eslint-disable api/db-transaction-exemptions */\n${f.marked.replace("eslint-disable-next-line", "eslint-disable")}`,
      );
      expect((await f.check()).status).not.toBe(0);
    });
  },
);

test.concurrent(
  "moving a legacy transaction to another file is not grandfathered",
  async () => {
    await withFixture(async (f) => {
      await f.write(codeFile, "export const result = 1;");
      await f.write("turbo/apps/api/scripts/moved.ts", f.marked);
      expect((await f.check()).stderr).toContain("duplicated, or moved");
    });
  },
);

test("a necessary billing reason is separate from the legacy registry", async () => {
  await withFixture(async (f) => {
    await f.write(
      codeFile,
      "export async function settle() {\n// eslint-disable-next-line api/no-db-transaction -- Billing atomicity: ledger debit and wallet update must commit together; single-statement alternative: the two writes require independent invariant checks.\nawait db.transaction(work);\n}",
    );
    await f.write(
      transactionBaselinePath,
      JSON.stringify({ ...f.baseline, sites: [] }),
    );
    const result = await f.check();
    expect(result.status, result.stderr).toBe(0);
    expect(result.stdout).toContain("1 billing exceptions");
    await f.write(
      codeFile,
      "// eslint-disable-next-line api/no-db-transaction -- billing\nawait db.transaction(work);",
    );
    expect((await f.check()).status).not.toBe(0);
  });
});

test("standalone SQL uses a next-line SQL comment and does not confuse quoted directives", async () => {
  const root = await mkdtemp(join(tmpdir(), "transaction-sql-"));
  try {
    const file = "turbo/packages/db/scripts/example.sql";
    const code =
      "-- eslint-disable-next-line api/no-db-transaction -- Billing atomicity: wallet and ledger must commit together; single-statement alternative: independent checks are required.\nBEGIN;\nUPDATE wallet SET balance = 1; COMMIT;";
    for (const newline of ["\n", "\r\n", "\r"]) {
      const result = await scanTransactionSources(
        [{ file, code: code.replaceAll("\n", newline) }],
        root,
      );
      expect(result).toHaveLength(1);
      expect(result[0].site.line).toBe(2);
      expect(result[0].exemption?.kind).toBe("billing");
    }
    expect(
      await scanTransactionSources(
        [
          {
            file,
            code: "DO $$ BEGIN\n-- eslint-disable-next-line api/no-db-transaction\nPERFORM 1; END $$;",
          },
        ],
        root,
      ),
    ).toEqual([]);
  } finally {
    await rm(root, { recursive: true, force: true });
  }
});

const packageEslintCache = new Map<string, TSESLint.FlatESLint>();
function getPackageEslint(cwd: URL): TSESLint.FlatESLint {
  const cwdPath = fileURLToPath(cwd);
  let eslint = packageEslintCache.get(cwdPath);
  if (!eslint) {
    eslint = new TSESLint.FlatESLint({ cwd: cwdPath });
    packageEslintCache.set(cwdPath, eslint);
  }
  return eslint;
}

test.each([
  {
    cwd: new URL("../../../../../apps/api/", import.meta.url),
    file: "src/signals/services/billing-new.service.ts",
  },
  {
    cwd: new URL("../../../../../apps/api/", import.meta.url),
    file: "src/signals/routes/__tests__/new-transaction.test.ts",
  },
  {
    cwd: new URL("../../../../../apps/api/", import.meta.url),
    file: "scripts/new-transaction.ts",
  },
  {
    cwd: new URL("../../../../db/", import.meta.url),
    file: "scripts/new-transaction.ts",
  },
  {
    cwd: new URL("../../../../db/", import.meta.url),
    file: "src/migrations/9999_new_transaction.sql",
  },
  ...["mts", "cts", "jsx"].flatMap((extension) => {
    return [
      {
        cwd: new URL("../../../../../apps/api/", import.meta.url),
        file: `scripts/new-transaction.${extension}`,
      },
      {
        cwd: new URL("../../../../db/", import.meta.url),
        file: `scripts/new-transaction.${extension}`,
      },
    ];
  }),
])(
  "the real package config rejects transactions in $file",
  async ({ cwd, file }) => {
    const eslint = getPackageEslint(cwd);
    const [result] = await eslint.lintText(
      file.endsWith(".sql")
        ? "BEGIN; SELECT 1; COMMIT;"
        : "export const result = db.transaction(work);",
      { filePath: file },
    );
    expect(result.messages).toContainEqual(
      expect.objectContaining({ ruleId: "api/no-db-transaction", severity: 2 }),
    );
  },
);
