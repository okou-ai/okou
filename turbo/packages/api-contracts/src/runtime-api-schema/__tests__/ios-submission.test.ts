import { mkdtemp, readFile, rm, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { gzipSync } from "node:zlib";
import pinnedBuild from "../../../ios-submission/build.json" with { type: "json" };
import type { ClientResponseTransform } from "../../client-transforms/types";
import { runRuntimeApiSchemaCli } from "../command";
import { iosGatePolicy } from "../ios-policy";
import { auditedUnusedRoutes, checkIosSubmission } from "../ios-submission";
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

  it("matches the routes used by build 325 by HTTP method and path", async () => {
    const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
    const candidate = {
      ...original,
      routes: original.routes.filter(({ path }) => {
        return ![
          "/api/chat-connector-overview",
          "/api/remote-devices",
          "/api/ios-live-activities",
          "/api/chat-threads/:threadId/artifacts",
          "/api/realtime/token",
          "/api/projects",
          "/api/user-model-preference",
        ].includes(path);
      }),
    };
    const errors = await checkIosSubmission(pinned, candidate, null, []);
    expect(errors).toEqual([
      expect.stringContaining("GET /api/realtime/token "),
      expect.stringContaining("POST /api/projects "),
      expect.stringContaining("PUT /api/user-model-preference "),
    ]);
    const allRemoved = await checkIosSubmission(
      pinned,
      { ...original, routes: [] },
      null,
      [],
    );
    expect(allRemoved).toHaveLength(151);
  });

  it.each([
    { appStore: null, testFlight: "0.74.0", expected: 1 },
    { appStore: null, testFlight: "0.105.0", expected: 0 },
    { appStore: "0.105.0", testFlight: "0.105.0", expected: 1 },
  ])(
    "checks each audited removal with App Store floor $appStore and TestFlight floor $testFlight",
    async ({ appStore, testFlight, expected }) => {
      const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
      const retired = [
        "ios.remoteDevicesContract.list",
        "ios.remoteDevicesContract.create",
        "ios.remoteDevicesContract.approve",
        "ios.remoteDevicesContract.moveChannel",
        "ios.remoteDevicesContract.moveConnection",
        "ios.userPreferencesContract.get",
      ];
      const candidate = original.routes.filter(({ id }) => {
        return !retired.includes(id);
      });
      expect(original.routes.length - candidate.length).toBe(retired.length);
      const args = await submissionLintArgs(
        dir,
        pinned,
        candidate,
        original.routes,
      );
      await writeFile(
        join(dir, "floor.json"),
        JSON.stringify({
          appStoreMinimumSupportedVersion: appStore,
          testFlightMinimumSupportedVersion: testFlight,
        }),
      );
      const report = join(dir, "report.json");
      expect(
        await runRuntimeApiSchemaCli([...args, "--report-out", report]),
      ).toBe(expected);
      expect(JSON.parse(await readFile(report, "utf8"))).toMatchObject({
        findings: retired.map(() => {
          return { outcome: expected === 0 ? "proven" : "blocking" };
        }),
        errors: [],
      });
    },
  );

  it("retires only the chat-scoped artifact lookup after the 0.139.0 floor with build 325", async () => {
    const path = "/api/chat-threads/:id/artifact-mention-candidates";
    const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
    expect(original.routes).not.toContainEqual(
      expect.objectContaining({ method: "GET", path }),
    );
    const floor = {
      appStoreMinimumSupportedVersion: null,
      testFlightMinimumSupportedVersion: "0.139.0",
    };
    const previous = { ...floor, testFlightMinimumSupportedVersion: "0.105.0" };
    const store = { ...floor, appStoreMinimumSupportedVersion: "0.105.0" };
    const audit = auditedUnusedRoutes(pinnedBuild);
    const otherUpload = auditedUnusedRoutes({ ...pinnedBuild, build: "326" });
    const published = {
      "app-store": { ...pinnedBuild, publishedVersion: pinnedBuild.version },
    };
    expect(iosGatePolicy(floor, floor, {}, audit).iosRetiredRoutes).toEqual([
      `GET ${path}`,
    ]);
    expect(
      iosGatePolicy(
        floor,
        previous,
        { testflight: { ...build, version: "0.139.0" } },
        audit,
      ).iosRetiredRoutes,
    ).toEqual([]);
    expect(iosGatePolicy(store, store, {}, audit).iosRetiredRoutes).toEqual([]);
    expect(
      iosGatePolicy(floor, floor, published, audit).iosRetiredRoutes,
    ).toEqual([]);
    expect(
      iosGatePolicy(floor, floor, {}, otherUpload).iosRetiredRoutes,
    ).toEqual([]);
  });

  it("blocks removal of GET /api/org for production even though build 325 does not use it", async () => {
    const original = await readRuntimeApiSchemaDocument(pinnedSnapshot);
    const candidate = original.routes.filter(({ path }) => {
      return path !== "/api/org";
    });
    const args = await submissionLintArgs(
      dir,
      pinned,
      candidate,
      original.routes,
    );
    await writeFile(
      join(dir, "floor.json"),
      JSON.stringify({
        appStoreMinimumSupportedVersion: null,
        testFlightMinimumSupportedVersion: "0.105.0",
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
          route: "GET /api/org",
          kind: "route-removed",
          outcome: "blocking",
        },
      ],
      errors: [],
    });
  });

  it.each([
    ["GET", "/api/remote-devices"],
    ["POST", "/api/remote-devices"],
    ["GET", "/api/user-preferences"],
  ] as const)(
    "protects %s %s for a different upload of the same commit",
    async (method, path) => {
      const legacy = { ...newRoute, method, path };
      await writeFile(
        manifest,
        JSON.stringify({ ...pinnedBuild, build: "326" }),
      );
      await writeFile(
        join(dir, `${pinnedBuild.commit}.json.gz`),
        gzipSync(JSON.stringify({ ...submitted, routes: [legacy] })),
      );
      expect(await checkIosSubmission(manifest, submitted, null, [])).toEqual([
        expect.stringContaining(`${method} ${path} `),
      ]);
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
