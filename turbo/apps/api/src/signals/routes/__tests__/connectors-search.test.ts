import { randomUUID } from "node:crypto";

import { builtinConnectorsSearchContract } from "@okouai/api-contracts/contracts/connectors";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { builtinConnectorsRoutes } from "../connectors";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { createRouteMocks } from "./helpers/route-test";

const context = testContext();

interface Member {
  readonly userId: string;
  readonly orgId: string;
  readonly orgRole: "org:admin" | "org:member";
}

function newMember(orgRole: Member["orgRole"] = "org:admin"): Member {
  return {
    userId: `user_${randomUUID()}`,
    orgId: `org_${randomUUID()}`,
    orgRole,
  };
}

async function search(member: Member, keyword?: string) {
  createRouteMocks(context).clerk.session(
    member.userId,
    member.orgId,
    member.orgRole,
  );
  const client = setupApp({ context, routes: builtinConnectorsRoutes })(
    builtinConnectorsSearchContract,
  );
  const response = await accept(
    client.search({
      headers: { authorization: "Bearer clerk-session" },
      query: keyword === undefined ? {} : { keyword },
    }),
    [200],
  );
  return response.body.connectors;
}

function authMethodsOf(
  connectors: Awaited<ReturnType<typeof search>>,
  slug: string,
) {
  return connectors.find((connector) => {
    return connector.slug === slug;
  })?.authMethods;
}

describe("GET /api/connectors/search", () => {
  it("connectors-search-002 lists between 1 and 100 connectors without a keyword", async () => {
    const connectors = await search(newMember());

    expect(connectors.length).toBeGreaterThanOrEqual(1);
    expect(connectors.length).toBeLessThanOrEqual(100);
  });

  it("connectors-search-003 ranks exact names and finds descriptions and tags", async () => {
    const member = newMember();
    expect((await search(member, "GitHub"))[0]?.slug).toBe("github");
    expect((await search(member, "LLM"))[0]?.slug).toBe("openai");
    await expect(search(member, "permission behavior")).resolves.toContainEqual(
      expect.objectContaining({ slug: "slack" }),
    );
  });

  it.each([
    [
      "Drive",
      "google-workspace-drive-mcp",
      FeatureSwitchKey.GoogleOAuthRemediation,
    ],
    [
      "Slides",
      "google-workspace-slides-mcp",
      FeatureSwitchKey.GoogleOAuthRemediation,
    ],
    [
      "Docs",
      "google-workspace-docs-mcp",
      FeatureSwitchKey.GoogleDocsOAuthRemediation,
    ],
    [
      "Sheets",
      "google-workspace-sheets-mcp",
      FeatureSwitchKey.GoogleSheetsOAuthRemediation,
    ],
  ])(
    "exposes the Google %s connection only to the opted-in member",
    async (name, slug, key) => {
      const member = newMember();
      const other = { ...newMember(), orgId: member.orgId };
      const shared = key === FeatureSwitchKey.GoogleOAuthRemediation;
      await updateFeatureSwitchesForUser(context, member, {
        [key]: true,
      });
      await updateFeatureSwitchesForUser(context, other, {
        [FeatureSwitchKey.GoogleOAuthRemediation]: !shared,
      });
      const results = await search(member, name);
      expect(results).toContainEqual(
        expect.objectContaining({
          slug,
          label: "Google " + name,
          authMethods: ["oauth"],
        }),
      );
      const keyword =
        name === "Slides" ? "Slides" : "google-" + name.toLowerCase();
      const matches = await search(member, keyword);
      const client = setupApp({ context, routes: builtinConnectorsRoutes })(
        builtinConnectorsSearchContract,
      );
      const first = await accept(
        client.search({
          headers: { authorization: "Bearer clerk-session" },
          query: { keyword, limit: 1, includeCustom: "true" },
        }),
        [200],
      );
      expect(first.body).toMatchObject({
        [name.toLowerCase() + "McpOnly"]: true,
        total: matches.length,
        connectors: [{ slug }],
      });
      expect(first.body).not.toHaveProperty("gmailMcpOnly");
      const google = await search(member, "google");
      for (const sibling of ["drive", "slides", "docs", "sheets"]) {
        if (sibling === name.toLowerCase()) {
          continue;
        }
        if (shared && (sibling === "drive" || sibling === "slides")) {
          expect(first.body).toHaveProperty(sibling + "McpOnly", true);
        } else {
          expect(first.body).not.toHaveProperty(sibling + "McpOnly");
          expect(
            authMethodsOf(google, "google-workspace-" + sibling + "-mcp"),
          ).toBeUndefined();
        }
      }
      expect(
        authMethodsOf(await search(member, "gmail"), "google-gmail-mcp"),
      ).toStrictEqual(shared ? ["oauth"] : undefined);
      expect(
        authMethodsOf(await search(other, "gmail"), "google-gmail-mcp"),
      ).toStrictEqual(shared ? undefined : ["oauth"]);
      if (name !== "Slides") {
        expect(results).toContainEqual(
          expect.objectContaining({
            slug: keyword,
            label: "Google " + name + " (Legacy)",
          }),
        );
      }
      expect(authMethodsOf(await search(other, name), slug)).toBeUndefined();
      expect(
        authMethodsOf(await search(other, "drive"), "google-drive"),
      ).toStrictEqual(["oauth"]);
    },
  );

  it("prefers visible Gmail MCP before limiting results for the opted-in member only", async () => {
    const member = newMember();
    const other = { ...newMember(), orgId: member.orgId };
    await updateFeatureSwitchesForUser(context, member, {
      [FeatureSwitchKey.GoogleOAuthRemediation]: true,
    });
    await updateFeatureSwitchesForUser(context, other, {
      [FeatureSwitchKey.GoogleOAuthRemediation]: false,
    });
    await expect(search(other, "gmail")).resolves.toMatchObject([
      { slug: "gmail", label: "Gmail", authMethods: ["oauth"] },
    ]);
    const matches = await search(member, "Gmail");
    expect(matches).toMatchObject([
      { slug: "google-gmail-mcp", label: "Gmail", score: 100 },
      { slug: "gmail", label: "Gmail (Legacy)", authMethods: ["oauth"] },
    ]);
    const client = setupApp({ context, routes: builtinConnectorsRoutes })(
      builtinConnectorsSearchContract,
    );
    const first = await accept(
      client.search({
        headers: { authorization: "Bearer clerk-session" },
        query: { keyword: "gmail", limit: 1, includeCustom: "true" },
      }),
      [200],
    );
    expect(first.body).toMatchObject({
      gmailMcpOnly: true,
      total: matches.length,
      connectors: [matches[0]],
    });
  });

  it.each(["GH_TOKEN", "GH_API_KEY"])(
    "does not find GitHub by the private identifier %s",
    async (keyword) => {
      const member = newMember();
      const matches = await search(member, keyword);
      expect(authMethodsOf(matches, "github")).toBeUndefined();
    },
  );

  it.each(["git%ub", "git_ub", "%", "\\"])(
    "reads %j as literal text, not as a pattern",
    async (keyword) => {
      const matches = await search(newMember(), keyword);
      expect(authMethodsOf(matches, "github")).toBeUndefined();
    },
  );

  it("finds a connector when only some words of the query match it", async () => {
    const matches = await search(newMember(), "github zzunmatched");
    expect(authMethodsOf(matches, "github")).toBeDefined();
  });

  it("limits matches after ranking and reports the visible total", async () => {
    const member = newMember();
    const matches = await search(member, "google");
    const client = setupApp({ context, routes: builtinConnectorsRoutes })(
      builtinConnectorsSearchContract,
    );
    const response = await accept(
      client.search({
        headers: { authorization: "Bearer clerk-session" },
        query: { keyword: "google", limit: 1 },
      }),
      [200],
    );
    expect(matches.length).toBeGreaterThan(1);
    expect(response.body).toStrictEqual({
      total: matches.length,
      connectors: [matches[0]],
    });
  });

  it("connectors-search-008 shows the test OAuth device connector once the member enables it", async () => {
    const member = newMember();
    await updateFeatureSwitchesForUser(context, member, {
      [FeatureSwitchKey.TestOauthConnector]: true,
    });

    const connectors = await search(member, "test oauth device");

    expect(authMethodsOf(connectors, "test-oauth-device")).toStrictEqual([
      "oauth",
      "api",
    ]);
  });

  it("connectors-search-010 offers LinkedIn OAuth to an ordinary workspace member", async () => {
    const connectors = await search(newMember("org:member"), "linkedin");

    expect(authMethodsOf(connectors, "linkedin")).toStrictEqual(["oauth"]);
  });

  it("connectors-search-011 exposes OpenAI as api-token only", async () => {
    const connectors = await search(newMember());

    expect(authMethodsOf(connectors, "openai")).toStrictEqual(["api-token"]);
  });
});
