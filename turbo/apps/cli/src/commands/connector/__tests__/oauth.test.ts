import { http, HttpResponse } from "msw";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { server } from "../../../mocks/server";
import {
  authCodeMethod,
  catalogStatusItem,
  stubConnectorCatalog,
} from "../../__tests__/helpers/connector-catalog";
import {
  customMcpConnector,
  stubCustomConnectors,
} from "../../__tests__/helpers/custom-connectors";
import { connectorOAuthCommand, connectorOAuthStartCommand } from "../oauth";

const ID = "11111111-1111-4111-8111-111111111111";
const SECRET = "oauth-secret-must-not-appear";
const URL =
  "http://localhost:3000/actions/a72c2739-e57b-41bd-9f61-ac14b47eb612";

describe("connector oauth start", () => {
  const log = vi.spyOn(console, "log").mockImplementation(() => {});
  beforeEach(() => {
    vi.stubEnv("OKOU_TOKEN", "test-token");
    vi.stubEnv("OKOU_API_BACKEND_URL", "http://localhost:3000");
    for (const key of ["add", "reconnect", "accountName", "authMethod", "json"])
      connectorOAuthStartCommand.setOptionValue(key, undefined);
    server.use(stubCustomConnectors([]));
  });
  afterEach(() => {
    log.mockClear();
    vi.unstubAllEnvs();
  });

  it.each([
    ["auth-code", "oauth"],
    ["openid-auth", "openid"],
    ["automatic", "automatic"],
  ] as const)(
    "starts %s using only the member account intent",
    async (grantKind, path) => {
      server.use(
        stubConnectorCatalog([
          catalogStatusItem({
            connectorSlug: "github",
            authMethods: [{ ...authCodeMethod("oauth"), grantKind }],
          }),
        ]),
        http.post(
          `http://localhost:3000/api/connectors/github/${path}/start`,
          async ({ request }) => {
            expect(await request.json()).toEqual({
              authMethod: "oauth",
              account: { intent: "reconnect", connectionId: ID },
            });
            return HttpResponse.json({
              ...(grantKind === "automatic" ? { result: "authorization" } : {}),
              authorizationUrl: URL,
              oauthAttemptId: ID,
              accessToken: SECRET,
              token: SECRET,
              sessionToken: SECRET,
              clientSecret: SECRET,
            });
          },
        ),
      );
      await connectorOAuthCommand.parseAsync([
        "node",
        "okou",
        "start",
        "github",
        "--reconnect",
        ID,
        "--json",
      ]);
      const output = log.mock.calls.flat().join("\n");
      expect(JSON.parse(output)).toEqual({
        result: "authorization",
        authorizationUrl: URL,
        oauthAttemptId: ID,
      });
      expect(output).not.toContain(SECRET);
    },
  );

  it("prints the full Okou confirmation link and tracking ID in text mode", async () => {
    server.use(
      stubConnectorCatalog([
        catalogStatusItem({
          connectorSlug: "github",
          authMethods: [authCodeMethod("oauth")],
        }),
      ]),
      http.post(
        "http://localhost:3000/api/connectors/github/oauth/start",
        ({ request }) => {
          expect(request.headers.get("x-client-type")).toBe("CLI");
          return HttpResponse.json({
            authorizationUrl: URL,
            oauthAttemptId: ID,
          });
        },
      ),
    );
    await connectorOAuthCommand.parseAsync([
      "node",
      "okou",
      "start",
      "github",
      "--add",
    ]);
    expect(log.mock.calls.flat()).toContain(URL);
    expect(log.mock.calls.flat()).toContain(`OAuth attempt ID: ${ID}`);
  });

  it("prints the completed custom automatic account identity without credentials", async () => {
    const connector = customMcpConnector({
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });
    server.use(
      stubConnectorCatalog([]),
      stubCustomConnectors([connector]),
      http.post(
        `http://localhost:3000/api/custom-connectors/${connector.id}/oauth2/start`,
        async ({ request }) => {
          expect(await request.json()).toEqual({
            account: { intent: "add", displayName: "Work" },
          });
          return HttpResponse.json({
            result: "connected",
            connector: {
              ...connector,
              clientSecret: SECRET,
            },
            connectionId: ID,
            password: SECRET,
          });
        },
      ),
    );
    await connectorOAuthCommand.parseAsync([
      "node",
      "okou",
      "start",
      `custom:${connector.id}`,
      "--add",
      "--account-name",
      "Work",
      "--json",
    ]);
    expect(JSON.parse(log.mock.calls.flat().join("\n"))).toEqual({
      result: "connected",
      connectionId: ID,
    });
  });

  it("starts custom OAuth with the exact reconnect identity", async () => {
    const connector = customMcpConnector({
      authMode: "automatic",
      fields: [],
      headerInjections: [],
      queryInjections: [],
    });
    server.use(
      stubConnectorCatalog([]),
      stubCustomConnectors([connector]),
      http.post(
        `http://localhost:3000/api/custom-connectors/${connector.id}/oauth2/start`,
        async ({ request }) => {
          expect(await request.json()).toEqual({
            account: { intent: "reconnect", connectionId: ID },
          });
          return HttpResponse.json({
            result: "authorization",
            authorizationUrl: URL,
            oauthAttemptId: ID,
            connectionId: ID,
            clientSecret: SECRET,
          });
        },
      ),
    );
    await connectorOAuthCommand.parseAsync([
      "node",
      "okou",
      "start",
      `custom:${connector.id}`,
      "--reconnect",
      ID,
      "--json",
    ]);
    expect(JSON.parse(log.mock.calls.flat().join("\n"))).toEqual({
      result: "authorization",
      authorizationUrl: URL,
      oauthAttemptId: ID,
      connectionId: ID,
    });
  });

  it("preserves the explicit builtin automatic account ID as the canonical completion identity", async () => {
    server.use(
      stubConnectorCatalog([
        catalogStatusItem({
          connectorSlug: "github",
          authMethods: [
            {
              ...authCodeMethod("oauth"),
              grantKind: "automatic",
              supportsRefresh: true,
            },
          ],
        }),
      ]),
      http.post(
        "http://localhost:3000/api/connectors/github/automatic/start",
        () => {
          return HttpResponse.json({
            result: "connected",

            connectionId: ID,
            accessToken: SECRET,
          });
        },
      ),
    );
    await connectorOAuthCommand.parseAsync([
      "node",
      "okou",
      "start",
      "github",
      "--reconnect",
      ID,
      "--json",
    ]);
    expect(JSON.parse(log.mock.calls.flat().join("\n"))).toEqual({
      result: "connected",
      connectionId: ID,
    });
  });
});
