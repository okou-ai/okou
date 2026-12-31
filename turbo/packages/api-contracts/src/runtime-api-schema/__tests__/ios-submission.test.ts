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

const auditedRetiredRoutes = [
  "GET /api/chat-connector-overview",
  "GET /api/browser/authorization-requests/:requestToken",
  "POST /api/ios-notifications/prefetch",
  "GET /api/voice-io/quota",
  "POST /api/voice-io/transcribe/segment",
  "POST /api/voice-io/polish/segments",
] as const;

const prelaunchTestFlightPolicy = {
  appStoreMinimumSupportedVersion: null,
  testFlightMinimumSupportedVersion: "0.153.0",
} as const;

async function runAuditedRetirementCli(
  dir: string,
  original: RuntimeApiSchemaDocument,
  options: {
    baseTestFlightMinimum: string;
    candidateTestFlightMinimum?: string;
    availability: unknown;
  },
): Promise<{ exitCode: number; report: unknown }> {
  const remaining = original.routes.filter((item) => {
    return !auditedRetiredRoutes.includes(
      `${item.method} ${item.path}` as (typeof auditedRetiredRoutes)[number],
    );
  });
  const args = await submissionLintArgs(
    dir,
    pinned,
    remaining,
    original.routes,
  );
  const floor = join(dir, "floor.json");
  await writeFile(
    floor,
    JSON.stringify({
      ...prelaunchTestFlightPolicy,
      testFlightMinimumSupportedVersion: options.baseTestFlightMinimum,
    }),
  );
  if (options.candidateTestFlightMinimum !== undefined) {
    const raised = join(dir, "raised.json");
    await writeFile(
      raised,
      JSON.stringify({
        ...prelaunchTestFlightPolicy,
        testFlightMinimumSupportedVersion: options.candidateTestFlightMinimum,
      }),
    );
    args[args.indexOf("--ios-floor") + 1] = raised;
  }
  const receipt = join(dir, "availability.json");
  const report = join(dir, "report.json");
  await writeFile(receipt, JSON.stringify(options.availability));
  const exitCode = await runRuntimeApiSchemaCli([
    ...args,
    "--ios-availability",
    receipt,
    "--report-out",
    report,
  ]);
  return {
    exitCode,
    report: JSON.parse(await readFile(report, "utf8")),
  };
}

describe("submitted iOS build compatibility", () => {
  let pinnedDocument: RuntimeApiSchemaDocument;
  let dir: string;
  let manifest: string;
  let snapshot: string;
  beforeAll(async () => {
    pinnedDocument = await readRuntimeApiSchemaDocument(pinnedSnapshot);
  });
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
    expect(await checkIosSubmission(pinned, pinnedDocument, null, [])).toEqual(
      [],
    );
    const errors = await checkIosSubmission(
      pinned,
      { ...pinnedDocument, routes: [] },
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
    const result = await runAuditedRetirementCli(dir, pinnedDocument, {
      baseTestFlightMinimum: "0.153.0",
      availability: {},
    });
    expect(result.exitCode).toBe(0);
    expect(result.report).toMatchObject({
      findings: expect.arrayContaining(
        auditedRetiredRoutes.map((key) => {
          return expect.objectContaining({ route: key, outcome: "proven" });
        }),
      ),
      errors: [],
    });
  });

  it("blocks retiring audited routes once App Store publishes the submitted build", async () => {
    const result = await runAuditedRetirementCli(dir, pinnedDocument, {
      baseTestFlightMinimum: "0.153.0",
      availability: {
        "app-store": { ...pinnedBuild, publishedVersion: pinnedBuild.version },
      },
    });
    expect(result.exitCode).toBe(1);
    expect(result.report).toMatchObject({
      findings: expect.arrayContaining(
        auditedRetiredRoutes.map((key) => {
          return expect.objectContaining({ route: key, outcome: "blocking" });
        }),
      ),
      errors: [],
    });
  });

  it("blocks retiring audited routes below the deployed pre-launch TestFlight minimum", async () => {
    const result = await runAuditedRetirementCli(dir, pinnedDocument, {
      baseTestFlightMinimum: "0.152.0",
      availability: {},
    });
    expect(result.exitCode).toBe(1);
  });

  it("blocks retiring audited routes when the pre-launch TestFlight minimum is raised in the same PR", async () => {
    const result = await runAuditedRetirementCli(dir, pinnedDocument, {
      baseTestFlightMinimum: "0.152.0",
      candidateTestFlightMinimum: "0.153.0",
      availability: { testflight: pinnedBuild },
    });
    expect(result.exitCode).toBe(1);
  });

  it("keeps the same route protected for a different submission even after production has dropped it", async () => {
    const remaining = pinnedDocument.routes.filter((item) => {
      return item.path !== "/api/voice-io/quota";
    });
    await writeFile(
      manifest,
      JSON.stringify({ ...pinnedBuild, commit: build.commit }),
    );
    await writeFile(snapshot, gzipSync(JSON.stringify(pinnedDocument)));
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
    const candidate = pinnedDocument.routes.map((item) => {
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
