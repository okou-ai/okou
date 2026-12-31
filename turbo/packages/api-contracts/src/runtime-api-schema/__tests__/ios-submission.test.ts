import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { gzipSync } from "node:zlib";
import pinnedBuild from "../../../ios-submission/build.json" with { type: "json" };
import type { ClientResponseTransform } from "../../client-transforms/types";
import { runRuntimeApiSchemaCli } from "../command";
import { checkIosSubmission } from "../ios-submission";
import {
  readRuntimeApiSchemaDocument,
  type RuntimeApiRouteSnapshot,
  type RuntimeApiSchemaDocument,
} from "../schema";

const pins = join(import.meta.dirname, "../../../ios-submission");
const pinned = join(pins, "build.json");
const pinnedSnapshot = join(pins, `${pinnedBuild.commit}.json.gz`);
const build = { version: "0.73.0", build: "252", commit: "a".repeat(40) };
const route: RuntimeApiRouteSnapshot = {
  owner: "ios",
  id: "ios.example",
  method: "GET",
  path: "/api/example",
  request: {},
  responses: { "200": { kind: "json-schema", schema: { type: "string" } } },
};
const newRoute = { ...route, id: "ios.new", path: "/api/new" };
const submitted: RuntimeApiSchemaDocument = {
  schemaFormatVersion: 1,
  packageName: "@okouai/api-contracts",
  packageVersion: "1.0.0",
  generatedAt: "2026-11-27T00:00:00Z",
  routes: [route],
};
const transform: ClientResponseTransform = {
  client: "ios",
  method: route.method,
  path: route.path,
  status: 200,
  maxVersion: build.version,
  since: "#1",
  transform: (body) => {
    return String(body);
  },
};

async function submissionLintArgs(
  dir: string,
  manifest: string,
  candidateRoutes: RuntimeApiSchemaDocument["routes"],
  baselineRoutes: RuntimeApiSchemaDocument["routes"] = [newRoute],
): Promise<string[]> {
  const baseline = join(dir, "baseline.json");
  const current = join(dir, "current.json");
  const floor = join(dir, "floor.json");
  await writeFile(
    baseline,
    JSON.stringify({ ...submitted, routes: baselineRoutes }),
  );
  await writeFile(
    current,
    JSON.stringify({ ...submitted, routes: candidateRoutes }),
  );
  await writeFile(
    floor,
    JSON.stringify({
      appStoreMinimumSupportedVersion: null,
      testFlightMinimumSupportedVersion: "0.74.0",
    }),
  );
  return [
    "lint",
    "--against",
    baseline,
    "--base-schema",
    baseline,
    "--current",
    current,
    "--block-owner",
    "ios",
    "--ios-floor",
    floor,
    "--ios-base-floor",
    floor,
    "--ios-submission",
    manifest,
  ];
}

describe("submitted iOS build compatibility", () => {
  let dir: string;
  let manifest: string;
  let snapshot: string;
  beforeEach(async () => {
    dir = await mkdtemp(join(tmpdir(), "ios-submission-"));
    manifest = join(dir, "build.json");
    snapshot = join(dir, `${build.commit}.json.gz`);
    await writeFile(manifest, JSON.stringify(build));
    await writeFile(snapshot, gzipSync(JSON.stringify(submitted)));
  });
  afterEach(async () => {
    await rm(dir, { recursive: true, force: true });
  });

  it("protects all other build 435 registrations, including approvals and unreferenced routes", async () => {
    const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
    expect(await checkIosSubmission(pinned, original, null, [])).toEqual([]);
    const errors = await checkIosSubmission(
      pinned,
      { ...original, routes: [] },
      null,
      [],
    );
    expect(errors).toHaveLength(175);
    expect(errors).toEqual(
      expect.arrayContaining([
        expect.stringContaining(
          "Submitted iOS 0.155.4 (435): GET /api/chat/actions/:actionId ",
        ),
        expect.stringContaining("POST /api/chat/actions/:actionId/decision "),
        expect.stringContaining("POST /api/wallet/connect/status "),
        expect.stringContaining("POST /api/wallet/spend/status "),
        expect.stringContaining("PUT /api/remote-devices/:deviceId/access "),
        expect.stringContaining("GET /api/billing/usage-pack-credits "),
      ]),
    );
  });

  it("retires only audited routes at the already deployed pre-launch TestFlight minimum", async () => {
    const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
    const retired = [
      "GET /api/chat-connector-overview",
      "GET /api/browser/authorization-requests/:requestToken",
      "POST /api/ios-notifications/prefetch",
      "GET /api/voice-io/quota",
      "POST /api/voice-io/transcribe/segment",
      "POST /api/voice-io/polish/segments",
    ];
    const remaining = original.routes.filter((item) => {
      return !retired.includes(`${item.method} ${item.path}`);
    });
    const args = await submissionLintArgs(
      dir,
      pinned,
      remaining,
      original.routes,
    );
    const receipt = join(dir, "availability.json");
    const report = join(dir, "report.json");
    const floor = join(dir, "floor.json");
    const policy = {
      appStoreMinimumSupportedVersion: null,
      testFlightMinimumSupportedVersion: "0.153.0",
    };
    await writeFile(floor, JSON.stringify(policy));
    const run = async (evidence: unknown) => {
      await writeFile(receipt, JSON.stringify(evidence));
      return await runRuntimeApiSchemaCli([
        ...args,
        "--ios-availability",
        receipt,
        "--report-out",
        report,
      ]);
    };
    expect(await run({})).toBe(0);
    expect(JSON.parse(await readFile(report, "utf8"))).toMatchObject({
      findings: expect.arrayContaining(
        retired.map((key) => {
          return expect.objectContaining({ route: key, outcome: "proven" });
        }),
      ),
      errors: [],
    });
    expect(
      await run({
        "app-store": { ...pinnedBuild, publishedVersion: pinnedBuild.version },
      }),
    ).toBe(1);
    expect(JSON.parse(await readFile(report, "utf8"))).toMatchObject({
      findings: expect.arrayContaining(
        retired.map((key) => {
          return expect.objectContaining({ route: key, outcome: "blocking" });
        }),
      ),
      errors: [],
    });
    await writeFile(
      floor,
      JSON.stringify({
        ...policy,
        testFlightMinimumSupportedVersion: "0.152.0",
      }),
    );
    expect(await run({})).toBe(1);
    const raised = join(dir, "raised.json");
    await writeFile(raised, JSON.stringify(policy));
    args[args.indexOf("--ios-floor") + 1] = raised;
    expect(await run({ testflight: pinnedBuild })).toBe(1);
  });

  it("keeps the same route protected for a different submission even after production has dropped it", async () => {
    const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
    const remaining = original.routes.filter((item) => {
      return item.path !== "/api/voice-io/quota";
    });
    await writeFile(
      manifest,
      JSON.stringify({ ...pinnedBuild, commit: build.commit }),
    );
    await writeFile(snapshot, gzipSync(JSON.stringify(original)));
    const args = await submissionLintArgs(dir, manifest, remaining, remaining);
    const report = join(dir, "report.json");
    expect(
      await runRuntimeApiSchemaCli([...args, "--report-out", report]),
    ).toBe(1);
    expect(JSON.parse(await readFile(report, "utf8"))).toMatchObject({
      findings: [],
      errors: [
        {
          kind: "ios-submission-incompatible",
          message: expect.stringContaining("GET /api/voice-io/quota"),
        },
      ],
    });
  });

  it("blocks a submitted action that can only return errors even after production and main changed", async () => {
    const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
    const candidate = original.routes.map((item) => {
      if (item.method !== "GET" || item.path !== "/api/chat/actions/:actionId")
        return item;
      return { ...item, responses: { "404": item.responses["404"]! } };
    });
    const args = await submissionLintArgs(dir, pinned, candidate, candidate);
    const report = join(dir, "report.json");
    expect(
      await runRuntimeApiSchemaCli([...args, "--report-out", report]),
    ).toBe(1);
    expect(JSON.parse(await readFile(report, "utf8"))).toMatchObject({
      findings: [],
      errors: [
        {
          kind: "ios-submission-incompatible",
          message: expect.stringContaining(
            "GET /api/chat/actions/:actionId lost all success responses",
          ),
        },
      ],
    });
  });

  it("allows a remaining successful response but a transform cannot replace the last one", async () => {
    const success = route.responses["200"]!;
    const original = {
      ...route,
      responses: { "200": success, "202": success, "403": success },
    };
    await writeFile(
      snapshot,
      gzipSync(JSON.stringify({ ...submitted, routes: [original] })),
    );
    const remaining = { ...route, responses: { "202": success } };
    expect(
      await checkIosSubmission(
        manifest,
        { ...submitted, routes: [remaining] },
        null,
        [transform],
      ),
    ).toEqual([]);
    const retired = { ...route, responses: { "403": success } };
    expect(
      await checkIosSubmission(
        manifest,
        { ...submitted, routes: [retired] },
        null,
        [transform],
      ),
    ).toEqual([
      expect.stringContaining("GET /api/example lost all success responses"),
    ]);
  });

  it.each([
    { testFlight: "0.105.0", path: "/api/remote-devices" },
    {
      testFlight: "0.139.0",
      path: "/api/chat-threads/:id/artifact-mention-candidates",
    },
  ])(
    "blocks removal of GET $path from production at the former $testFlight exception",
    async ({ testFlight, path }) => {
      const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
      const args = await submissionLintArgs(dir, pinned, original.routes, [
        ...original.routes,
        { ...newRoute, path },
      ]);
      await writeFile(
        join(dir, "floor.json"),
        JSON.stringify({
          appStoreMinimumSupportedVersion: null,
          testFlightMinimumSupportedVersion: testFlight,
        }),
      );
      const report = join(dir, "report.json");
      expect(
        await runRuntimeApiSchemaCli([...args, "--report-out", report]),
      ).toBe(1);
      expect(JSON.parse(await readFile(report, "utf8"))).toMatchObject({
        findings: [
          {
            owner: "ios",
            route: `GET ${path}`,
            kind: "route-removed",
            outcome: "blocking",
          },
        ],
        errors: [],
      });
    },
  );

  it("blocks a removed route even after both production and main have dropped it", async () => {
    const args = await submissionLintArgs(dir, manifest, [newRoute]);
    const report = join(dir, "report.json");
    expect(
      await runRuntimeApiSchemaCli([...args, "--report-out", report]),
    ).toBe(1);
    expect(JSON.parse(await readFile(report, "utf8"))).toMatchObject({
      findings: [],
      errors: [
        {
          kind: "ios-submission-incompatible",
          message: expect.stringContaining(
            "Submitted iOS 0.73.0 (252): GET /api/example",
          ),
        },
      ],
    });
  });

  it("accepts a candidate that restores the submitted route", async () => {
    const args = await submissionLintArgs(dir, manifest, [route, newRoute]);
    expect(await runRuntimeApiSchemaCli(args)).toBe(0);
  });

  it("accepts a body transform only when the submitted build receives it", async () => {
    const changed: RuntimeApiSchemaDocument = {
      ...submitted,
      routes: [
        {
          ...route,
          responses: {
            "200": { kind: "json-schema", schema: { type: "number" } },
          },
        },
      ],
    };
    expect(
      await checkIosSubmission(manifest, changed, build.version, [transform]),
    ).toEqual([]);
    expect(
      await checkIosSubmission(manifest, changed, build.version, [
        { ...transform, maxVersion: "0.72.9" },
      ]),
    ).toContainEqual(expect.stringContaining("responses.200"));
  });

  it("blocks an unknown success status, a newly required request field, and a floor that rejects the build", async () => {
    const changed: RuntimeApiSchemaDocument = {
      ...submitted,
      routes: [
        {
          ...route,
          request: {
            query: {
              kind: "json-schema",
              schema: {
                type: "object",
                properties: { page: { type: "number" } },
                required: ["page"],
              },
            },
          },
          responses: { ...route.responses, "201": route.responses["200"]! },
        },
      ],
    };
    const errors = await checkIosSubmission(manifest, changed, "0.73.1", [
      { ...transform, status: 201 },
    ]);
    expect(errors).toEqual(
      expect.arrayContaining([
        expect.stringContaining("HTTP 426"),
        expect.stringContaining("request.query"),
        expect.stringContaining("responses.201"),
      ]),
    );
  });

  it("requires a readable, nonempty snapshot for the pinned commit", async () => {
    await writeFile(
      snapshot,
      gzipSync(JSON.stringify({ ...submitted, routes: [] })),
    );
    await expect(
      checkIosSubmission(manifest, submitted, null, []),
    ).rejects.toThrow("nonempty iOS-only API snapshot");
    await rm(snapshot);
    await expect(
      checkIosSubmission(manifest, submitted, null, []),
    ).rejects.toThrow("ENOENT");
  });
});
