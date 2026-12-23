import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import { test } from "node:test";
import { nativeConnectorAuthorizationResponse } from "../../turbo/apps/app-worker/src/native-connector-authorization.js";
import { waitForReadiness } from "./testflight-readiness.mjs";

const target = "a".repeat(40);
const previous = "b".repeat(40);
const candidate = {
  schemaFormatVersion: 1,
  routes: [{ owner: "ios", id: "ios.chat", method: "GET", path: "/api/chat" }],
};
const association =
  "https://app.okou.ai/.well-known/apple-app-site-association";
const expected = await nativeConnectorAuthorizationResponse(
  new Request(association),
  new URL(association),
).json();
const immediate = { timeoutMs: 0 };
const github = { repository: "example/app", token: "fixture" };

function production(
  t,
  {
    current = candidate,
    deployed = previous,
    snapshot = previous,
    digest,
    origin = expected,
    cdn = expected,
  } = {},
) {
  const bytes = JSON.stringify(current);
  const api = "https://api.github.com/repos/example/app/releases";
  t.mock.method(globalThis, "fetch", async (url, options) => {
    const authorization = new Headers(options.headers).get("authorization");
    if (url.startsWith(api)) {
      assert.equal(authorization, `Bearer ${github.token}`);
      if (url === `${api}/tags/runtime-api-schema-prod`)
        return Response.json({
          body: `Production schema\nCommit: ${snapshot}\n`,
          assets: [
            {
              name: "current.json",
              id: 123,
              digest:
                digest ??
                `sha256:${createHash("sha256").update(bytes).digest("hex")}`,
            },
          ],
        });
      if (url === `${api}/assets/123`) return new Response(bytes);
    }
    assert.equal(authorization, null);
    assert.equal(options.redirect, "error");
    if (url === "https://api.okou.ai/api/build-info")
      return Response.json({
        commitSha: typeof deployed === "function" ? deployed() : deployed,
      });
    if (url === association) return Response.json(origin);
    if (url === "https://app-site-association.cdn-apple.com/a/v1/app.okou.ai")
      return Response.json(cdn);
    throw new Error(`Unexpected request: ${url}`);
  });
}

test("a matching live API permits TestFlight before unrelated deployments", async (t) => {
  production(t, {
    current: {
      ...candidate,
      routes: [
        ...candidate.routes,
        { owner: "android", id: "android.settings" },
      ],
    },
  });
  await waitForReadiness(candidate, target, github, immediate);
});

test("new iOS contracts wait for the target to serve traffic", async (t) => {
  const next = {
    ...candidate,
    routes: [...candidate.routes, { owner: "ios", id: "ios.mail" }],
  };
  const commits = [previous, previous, target];
  production(t, { deployed: () => commits.shift() });
  await assert.rejects(
    waitForReadiness(next, target, github, immediate),
    /iOS API contracts/,
  );
  await waitForReadiness(next, target, github, { pollMs: 1, timeoutMs: 2_000 });
});

test("a schema for a different deployment cannot authorize an upload", async (t) => {
  production(t, { snapshot: target });
  await assert.rejects(
    waitForReadiness(candidate, target, github, immediate),
    /iOS API contracts/,
  );
});

test("rejects a replaced production schema even if the routes match", async (t) => {
  production(t, { digest: "sha256:invalid" });
  await assert.rejects(
    waitForReadiness(candidate, target, github, immediate),
    /digest mismatch/,
  );
});

test("a stale App Worker callback path blocks an otherwise ready release", async (t) => {
  const origin = structuredClone(expected);
  origin.applinks.details[0].components = [{ "/": "/obsolete" }];
  production(t, { deployed: target, origin });
  await assert.rejects(
    waitForReadiness(candidate, target, github, immediate),
    /App Worker association/,
  );
});

test("an updated origin does not prove Apple's cached association is ready", async (t) => {
  production(t, { cdn: { applinks: expected.applinks } });
  await assert.rejects(
    waitForReadiness(candidate, target, github, immediate),
    /Apple CDN association/,
  );
});

test("a changed request on an existing iOS route still requires deployment", async (t) => {
  production(t);
  const next = {
    ...candidate,
    routes: [
      {
        ...candidate.routes[0],
        request: { query: { kind: "json-schema", schema: { type: "object" } } },
      },
    ],
  };
  await assert.rejects(
    waitForReadiness(next, target, github, immediate),
    /iOS API contracts/,
  );
});

test("an unavailable production check cannot authorize an upload", async (t) => {
  t.mock.method(
    globalThis,
    "fetch",
    async () => new Response(null, { status: 503 }),
  );
  await assert.rejects(
    waitForReadiness(candidate, target, github, immediate),
    /HTTP 503/,
  );
});
