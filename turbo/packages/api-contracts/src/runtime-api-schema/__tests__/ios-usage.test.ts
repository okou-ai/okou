import { mkdir, mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { gzipSync } from "node:zlib";
import pinned from "../../../ios-submission/build.json" with { type: "json" };
import { runRuntimeApiSchemaCli } from "../command";

const previous = { version: "1.0.0", build: "20", commit: "a".repeat(40) };
const current = { version: "1.0.1", build: "21", commit: "b".repeat(40) };

let dir: string;
beforeEach(async () => {
  dir = await mkdtemp(join(tmpdir(), "ios-usage-"));
});
afterEach(async () => {
  await rm(dir, { recursive: true, force: true });
});

async function fixture(build: typeof current, keys: string[], swift: string) {
  const root = join(dir, build.commit);
  await mkdir(join(root, "ios"), { recursive: true });
  await writeFile(join(root, "ios", "Client.swift"), swift);
  await writeFile(join(root, "build.json"), JSON.stringify(build));
  const routes = keys.map((key) => {
    const [method, path] = key.split(" ");
    return { id: key, owner: "ios", method, path, request: {}, responses: {} };
  });
  const snapshot = {
    schemaFormatVersion: 1,
    packageName: "@okouai/api-contracts",
    packageVersion: "1.0.0",
    generatedAt: "2026-11-27T00:00:00Z",
    routes,
  };
  await writeFile(
    join(root, `${build.commit}.json.gz`),
    gzipSync(JSON.stringify(snapshot)),
  );
}

function report(against = join(dir, previous.commit, "build.json")) {
  return runRuntimeApiSchemaCli([
    "report-ios-usage",
    "--root",
    dir,
    "--current",
    join(dir, current.commit, "build.json"),
    "--against",
    against,
    "--out",
    join(dir, "report"),
  ]);
}

describe("iOS release usage reports", () => {
  it("compares each build's own Swift and snapshot and retains every call location", async () => {
    await fixture(
      previous,
      ["GET /api/org", "POST /api/items", "GET /api/removed"],
      'client.data("/api/items", method: "POST")\nclient.data("/api/removed")',
    );
    await fixture(
      current,
      ["GET /api/org", "POST /api/items", "GET /api/items/:id"],
      String.raw`client.request("/api/org")
client.data("/api/items/\(id)")
client.data("/api/org")`,
    );

    expect(await report()).toBe(0);
    const json = await readFile(join(dir, "report", "usage.json"), "utf8");
    expect(JSON.parse(json)).toEqual({
      build: current,
      against: previous,
      routes: [
        {
          method: "GET",
          path: "/api/org",
          locations: [
            { file: "ios/Client.swift", line: 1 },
            { file: "ios/Client.swift", line: 3 },
          ],
        },
        { method: "POST", path: "/api/items", locations: [] },
        {
          method: "GET",
          path: "/api/items/:id",
          locations: [{ file: "ios/Client.swift", line: 2 }],
        },
      ],
      changes: {
        added: ["GET /api/items/:id"],
        restored: ["GET /api/org"],
        stopped: ["GET /api/removed", "POST /api/items"],
      },
    });
    const summary = await readFile(join(dir, "report", "summary.md"), "utf8");
    expect(summary).toContain("2 of 3");
    expect(summary).toMatch(/GET \/api\/org.*Client.swift:1/u);
    expect(summary).toMatch(/GET \/api\/removed.*Client.swift:2/u);
  });

  it("fails an ambiguous parameter match without writing a partial report", async () => {
    await fixture(
      current,
      ["GET /api/items/:id", "GET /api/items/:name"],
      String.raw`client.request("/api/items/\(id)")`,
    );
    await expect(report()).rejects.toThrow(/Client.swift:1.*multiple/u);
    await expect(
      readFile(join(dir, "report", "usage.json")),
    ).rejects.toMatchObject({ code: "ENOENT" });
  });

  it("does not classify a scan with zero references as an entirely unused inventory", async () => {
    await fixture(current, ["GET /api/org"], "struct Example {}");
    await expect(report()).rejects.toThrow(/No Swift API references/u);
  });

  it("rejects disagreement with the reviewed build even when one reference still matches", async () => {
    await fixture(current, ["GET /api/org"], 'client.request("/api/org")');
    const manifest = join(
      import.meta.dirname,
      "../../../ios-submission/build.json",
    );
    await mkdir(join(dir, pinned.commit, "ios"), { recursive: true });
    await writeFile(
      join(dir, pinned.commit, "ios", "Client.swift"),
      'client.request("/api/org")',
    );
    await expect(report(manifest)).rejects.toThrow(
      /reviewed audit.*GET \/api\/org/u,
    );
  });
});
