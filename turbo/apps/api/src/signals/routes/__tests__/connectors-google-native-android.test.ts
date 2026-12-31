import {
  startOAuth,
  completeOAuth,
  completeSdk,
} from "./helpers/connector-oauth-client";
import { createHash, randomBytes, randomUUID } from "node:crypto";

import {
  connectorAccountsContract,
  type ConnectorAccountMutationIntent,
} from "@okouai/api-contracts/contracts/connector-accounts";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { builtinConnectorOauthStartContract } from "@okouai/api-contracts/contracts/connectors";
import { HttpResponse, http } from "msw";
import { describe, expect, it } from "vitest";

import { accept, testContext } from "../../../__tests__/test-context";
import { setupApp } from "../../../__tests__/test-helpers";
import { mockEnv, mockOptionalEnv } from "../../../lib/env";
import { server } from "../../../mocks/server";
import { connectorOAuthCompletionContract } from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { connectorOAuthCompletionRoutes } from "../connector-oauth-completion";
import { connectorAccountRoutes } from "../connector-accounts";
import { builtinConnectorsRoutes } from "../connectors";
import { createRouteMocks } from "./helpers/route-test";
import { updateFeatureSwitchesForUser } from "./helpers/feature-switches";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";

const context = testContext();
const APP_ORIGIN = "https://app.okou.ai";
const GOOGLE_CLIENT_ID = "google-web-client-id.apps.googleusercontent.com";
const GOOGLE_CLIENT_SECRET = "google-web-client-secret";

const SEEDED_SCOPED_GOOGLE_SLUGS: readonly ConnectorSlug[] = Object.freeze([
  "gmail",
  "google-ads",
  "google-analytics",
  "google-forms",
  "google-sheets",
  "youtube",
]);

const SEEDED_UNSCOPED_GOOGLE_SLUGS: readonly ConnectorSlug[] = Object.freeze([
  "google-calendar",
  "google-docs",
  "google-drive",
  "google-meet",
  "google-maps",
]);

const YOUTUBE_FULL_SCOPES = [
  "https://www.googleapis.com/auth/youtube",
  "https://www.googleapis.com/auth/youtube.force-ssl",
  "https://www.googleapis.com/auth/youtube.readonly",
  "https://www.googleapis.com/auth/youtube.upload",
  "https://www.googleapis.com/auth/userinfo.email",
].join(" ");

const YOUTUBE_EMAIL_ALIAS_SCOPES = [
  "https://www.googleapis.com/auth/youtube",
  "https://www.googleapis.com/auth/youtube.force-ssl",
  "https://www.googleapis.com/auth/youtube.readonly",
  "https://www.googleapis.com/auth/youtube.upload",
  "email",
].join(" ");

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

function newMember(): Member {
  return { userId: `user_${randomUUID()}`, orgId: `org_${randomUUID()}` };
}

function as(member: Member) {
  createRouteMocks(context).clerk.session(member.userId, member.orgId);
  return { authorization: "Bearer clerk-session" };
}

function mockGoogleEnv(): void {
  mockEnv("APP_URL", APP_ORIGIN);
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_ID", GOOGLE_CLIENT_ID);
  mockOptionalEnv("GOOGLE_OAUTH_CLIENT_SECRET", GOOGLE_CLIENT_SECRET);
}

interface TokenExchangeCapture {
  readonly body: URLSearchParams;
}

function mockGoogleOAuthEndpoints(options: {
  readonly expectedRedirectUri: string;
  readonly grantedScope: string;
  readonly refreshToken?: string | null;
  readonly userId?: string;
  readonly email?: string;
}): TokenExchangeCapture[] {
  mockGoogleEnv();
  const captures: TokenExchangeCapture[] = [];
  const sub = options.userId ?? "google-user-sub-1";
  const email = options.email ?? "member@example.test";
  server.use(
    http.post("https://oauth2.googleapis.com/token", async ({ request }) => {
      const body = new URLSearchParams(await request.text());
      captures.push({ body });
      if (body.get("redirect_uri") !== options.expectedRedirectUri) {
        return HttpResponse.json(
          { error: "redirect_uri_mismatch" },
          { status: 400 },
        );
      }
      if (
        body.get("client_id") !== GOOGLE_CLIENT_ID ||
        body.get("client_secret") !== GOOGLE_CLIENT_SECRET
      ) {
        return HttpResponse.json({ error: "invalid_client" }, { status: 401 });
      }
      return HttpResponse.json({
        access_token: `google-access-${randomUUID()}`,
        ...(options.refreshToken === null
          ? {}
          : {
              refresh_token:
                options.refreshToken ?? `google-refresh-${randomUUID()}`,
            }),
        expires_in: 3600,
        token_type: "Bearer",
        scope: options.grantedScope,
      });
    }),
    http.get("https://openidconnect.googleapis.com/v1/userinfo", () => {
      return HttpResponse.json({
        sub,
        email,
        name: "Google Member",
      });
    }),
    http.get("https://www.googleapis.com/oauth2/v2/userinfo", () => {
      return HttpResponse.json({
        id: sub,
        email,
        name: "Google Member",
      });
    }),
  );
  return captures;
}

function startClient() {
  return setupApp({ context, routes: builtinConnectorsRoutes })(
    builtinConnectorOauthStartContract,
  );
}

function accountsClient() {
  return setupApp({ context, routes: connectorAccountRoutes })(
    connectorAccountsContract,
  );
}

async function startAndroidGoogleOAuth(
  member: Member,
  connectorSlug: ConnectorSlug,
  options: {
    readonly nativeAppAuthorization?: "ios" | "android";
    readonly nativeCallback?: "ios-https" | "android-https";
    readonly account?: ConnectorAccountMutationIntent;
    readonly proofHash?: string;
  } = {},
) {
  const response = await accept(
    startOAuth(
      context,
      ({ extraHeaders, completion }) => {
        return startClient().start({
          extraHeaders,
          params: { connectorSlug },
          headers: as(member),
          body: {
            authMethod: "oauth",
            ...("nativeCallback" in options
              ? options.nativeCallback
                ? { nativeCallback: options.nativeCallback }
                : {}
              : { nativeCallback: "android-https" as const }),
            ...("nativeAppAuthorization" in options
              ? options.nativeAppAuthorization
                ? { nativeAppAuthorization: options.nativeAppAuthorization }
                : {}
              : { nativeAppAuthorization: "android" as const }),
            account: options.account ?? { intent: "add" },
            completion: options.proofHash
              ? { mode: "native", proofHash: options.proofHash }
              : completion,
          },
        });
      },
      {
        native: !("nativeCallback" in options) || !!options.nativeCallback,
        login: () => {
          return as(member);
        },
      },
    ),
    [200],
  );
  return response.body;
}

async function completeGoogleSdk(
  started: Awaited<ReturnType<typeof startAndroidGoogleOAuth>>,
  code: string,
) {
  return await accept(
    completeSdk(context, started.oauthAttemptId, {
      state: requireNativeState(started),
      code,
    }),
    [200],
  );
}

async function readCompletionReceipt(
  member: Member,
  connectorSlug: ConnectorSlug,
  attemptId: string,
) {
  return await accept(
    accountsClient().oauthCompletion({
      headers: as(member),
      params: { attemptId },
      query: { kind: "builtin", connectorSlug },
    }),
    [200, 404],
  );
}

function requireGoogleNativeAuthorization(
  started: Awaited<ReturnType<typeof startAndroidGoogleOAuth>>,
) {
  const native = started.nativeAppAuthorization;
  if (native?.provider !== "google") {
    throw new Error("Expected nativeAppAuthorization with provider: google");
  }
  return native;
}

function requireNativeState(
  started: Awaited<ReturnType<typeof startAndroidGoogleOAuth>>,
): string {
  return requireGoogleNativeAuthorization(started).state;
}

function requireUrlState(authorizationUrl: string): string {
  const state = new URL(authorizationUrl).searchParams.get("state");
  if (!state) {
    throw new Error("Expected state query parameter in authorizationUrl");
  }
  return state;
}

describe("Android Google AuthorizationClient native OAuth", () => {
  it("keeps the registered Google browser redirect URI and exchanges with the matching S256 verifier", async () => {
    const member = newMember();
    const captures = mockGoogleOAuthEndpoints({
      expectedRedirectUri: `${APP_ORIGIN}/connectors/youtube/callback`,
      grantedScope: YOUTUBE_FULL_SCOPES,
    });
    const proof = randomBytes(32).toString("base64url");
    const started = await startAndroidGoogleOAuth(member, "youtube", {
      nativeAppAuthorization: undefined,
      proofHash: createHash("sha256").update(proof).digest("hex"),
    });
    const url = new URL(started.authorizationUrl);
    expect(url.searchParams.get("code_challenge_method")).toBe("S256");
    const query = {
      state: requireUrlState(started.authorizationUrl),
      code: "browser-code",
    };
    const client = setupApp({
      context,
      routes: connectorOAuthCompletionRoutes,
    })(connectorOAuthCompletionContract);
    const staged = await accept(
      client.submitReturn({
        body: { target: { kind: "builtin", connectorSlug: "youtube" }, query },
      }),
      [200],
    );
    const result = await accept(
      client.complete({
        headers: as(member),
        body: {
          kind: "return",
          attemptId: started.oauthAttemptId,
          ticket: staged.body.ticket,
          proof,
        },
      }),
      [200],
    );
    expect(result.body.status).toBe("success");
    const verifier = captures[0]?.body.get("code_verifier");
    if (!verifier) {
      throw new Error("Missing Google code verifier");
    }
    expect(createHash("sha256").update(verifier).digest("base64url")).toBe(
      url.searchParams.get("code_challenge"),
    );
  });

  it("accepts a direct result only for the registered SDK and initiating client", async () => {
    const member = newMember();
    const captures = mockGoogleOAuthEndpoints({
      expectedRedirectUri: "",
      grantedScope: YOUTUBE_FULL_SCOPES,
    });
    const proof = randomBytes(32).toString("base64url");
    const started = await startAndroidGoogleOAuth(member, "youtube", {
      proofHash: createHash("sha256").update(proof).digest("hex"),
    });
    const attemptId = started.oauthAttemptId;
    const query = { state: requireNativeState(started), code: "sdk-code" };
    const client = setupApp({
      context,
      routes: connectorOAuthCompletionRoutes,
    })(connectorOAuthCompletionContract);
    await accept(
      client.submitReturn({
        body: { target: { kind: "builtin", connectorSlug: "youtube" }, query },
      }),
      [400],
    );
    const headers = as(member);
    const body = { kind: "sdk", attemptId, proof, query } as const;
    await accept(
      client.complete({
        headers,
        body: { ...body, proof: randomBytes(32).toString("base64url") },
      }),
      [400],
    );
    await accept(
      client.complete({
        headers,
        body: { ...body, query: { ...query, state: randomUUID() } },
      }),
      [400],
    );
    expect(captures).toHaveLength(0);
    const result = await accept(client.complete({ headers, body }), [200]);
    expect(result.body.status).toBe("success");
    await accept(client.complete({ headers, body }), [400]);
    expect(captures).toHaveLength(1);
    expect(captures[0]?.body.get("code")).toBe(query.code);
    expect(captures[0]?.body.has("code_verifier")).toBeFalsy();
  });
  it("negotiates google nativeAppAuthorization for seeded Google connectors without leaking client_secret", async () => {
    mockGoogleEnv();
    const member = newMember();

    for (const slug of SEEDED_SCOPED_GOOGLE_SLUGS) {
      const started = await startAndroidGoogleOAuth(member, slug);
      const native = requireGoogleNativeAuthorization(started);
      expect(native.serverClientId).toBe(GOOGLE_CLIENT_ID);
      expect(native.scopes.length).toBeGreaterThan(0);
      expect(native.state).toMatch(/^android-https-v1:/u);
      expect(started.authorizationUrl).toContain(
        "https://accounts.google.com/o/oauth2/v2/auth",
      );
      expect(JSON.stringify(started)).not.toContain(GOOGLE_CLIENT_SECRET);
    }

    for (const slug of SEEDED_UNSCOPED_GOOGLE_SLUGS) {
      const started = await startAndroidGoogleOAuth(member, slug);
      expect(started.nativeAppAuthorization).toBeUndefined();
      expect(started.authorizationUrl).toContain(
        "https://accounts.google.com/o/oauth2/v2/auth",
      );
      expect(JSON.stringify(started)).not.toContain(GOOGLE_CLIENT_SECRET);
    }
  });

  it.each([
    ["google-gmail-mcp", undefined],
    ["google-workspace-drive-mcp", ["drive"]],
    ["google-workspace-slides-mcp", ["presentations"]],
    ["google-workspace-docs-mcp", ["documents"]],
    ["google-workspace-sheets-mcp", ["spreadsheets"]],
    [
      "google-workspace-calendar-mcp",
      ["calendar.calendarlist.readonly", "calendar.events"],
      FeatureSwitchKey.GoogleCalendarOAuthRemediation,
    ],
    [
      "google-workspace-people-mcp",
      ["contacts.readonly", "directory.readonly", "userinfo.profile"],
      FeatureSwitchKey.GoogleContactsOAuthRemediation,
    ],
  ] as const)(
    "negotiates the correct OAuth route and scopes for eligible %s members",
    async (slug, scopes, separate?: FeatureSwitchKey) => {
      const rollout = separate ?? FeatureSwitchKey.GoogleOAuthRemediation;
      mockGoogleEnv();
      const member = newMember();
      await updateFeatureSwitchesForUser(context, member, {
        [rollout]: true,
      });
      const started = await startAndroidGoogleOAuth(member, slug);
      if (scopes) {
        expect(started.nativeAppAuthorization).toMatchObject({
          provider: "google",
          scopes: [
            ...scopes.map((scope) => {
              return "https://www.googleapis.com/auth/" + scope;
            }),
            "https://www.googleapis.com/auth/userinfo.email",
          ],
        });
      } else {
        expect(started.nativeAppAuthorization).toBeUndefined();
      }
      expect(started.authorizationUrl).toContain(
        "https://accounts.google.com/o/oauth2/v2/auth",
      );
    },
  );

  it("selects the Android user client for legacy Gmail, Drive, Docs and Sheets only", async () => {
    mockGoogleEnv();
    mockOptionalEnv("GOOGLE_USER_OAUTH_CLIENT_ID", "user-client");
    mockOptionalEnv("GOOGLE_USER_OAUTH_CLIENT_SECRET", "user-secret");
    const member = newMember();
    const original = await startAndroidGoogleOAuth(member, "google-drive");
    expect(
      new URL(original.authorizationUrl).searchParams.get("client_id"),
    ).toBe(GOOGLE_CLIENT_ID);
    await updateFeatureSwitchesForUser(context, member, {
      _googleOAuthRemediation: true,
    });
    for (const slug of ["gmail", "google-sheets"] as const) {
      const started = await startAndroidGoogleOAuth(member, slug);
      expect(requireGoogleNativeAuthorization(started).serverClientId).toBe(
        "user-client",
      );
      expect(JSON.stringify(started)).not.toContain("user-secret");
    }
    for (const slug of ["google-drive", "google-docs"] as const) {
      const started = await startAndroidGoogleOAuth(member, slug);
      expect(
        new URL(started.authorizationUrl).searchParams.get("client_id"),
      ).toBe("user-client");
    }
    const forms = await startAndroidGoogleOAuth(member, "google-forms");
    expect(requireGoogleNativeAuthorization(forms).serverClientId).toBe(
      GOOGLE_CLIENT_ID,
    );
  });

  it("omits google nativeAppAuthorization for non-Google connectors and non-Android callers", async () => {
    mockGoogleEnv();
    mockOptionalEnv("NOTION_OAUTH_CLIENT_ID", "notion-client-id");
    mockOptionalEnv("NOTION_OAUTH_CLIENT_SECRET", "notion-client-secret");
    const member = newMember();

    const notionStarted = await startAndroidGoogleOAuth(member, "notion");
    expect(notionStarted.nativeAppAuthorization).toBeUndefined();

    const webGmail = await startAndroidGoogleOAuth(member, "gmail", {
      nativeCallback: undefined,
      nativeAppAuthorization: undefined,
    });
    expect(webGmail.nativeAppAuthorization).toBeUndefined();

    const iosGmail = await startAndroidGoogleOAuth(member, "gmail", {
      nativeCallback: "ios-https",
      nativeAppAuthorization: "ios",
    });
    expect(iosGmail.nativeAppAuthorization).toBeUndefined();
  });

  it("exchanges serverAuthCode via SDK proof with empty redirect_uri and records completion receipt for gmail and youtube", async () => {
    const member = newMember();

    for (const { slug, grantedScope } of [
      {
        slug: "gmail" as const,
        grantedScope:
          "openid https://www.googleapis.com/auth/userinfo.email https://www.googleapis.com/auth/userinfo.profile https://www.googleapis.com/auth/gmail.modify",
      },
      {
        slug: "youtube" as const,
        grantedScope: YOUTUBE_FULL_SCOPES,
      },
    ]) {
      const captures = mockGoogleOAuthEndpoints({
        expectedRedirectUri: "",
        grantedScope,
      });

      const started = await startAndroidGoogleOAuth(member, slug);
      const nativePayload = requireGoogleNativeAuthorization(started);

      const completed = await completeGoogleSdk(
        started,
        `4/0NativeCode-${slug}`,
      );

      expect(captures).toHaveLength(1);
      expect(captures[0]?.body.get("redirect_uri")).toBe("");
      expect(captures[0]?.body.get("code")).toBe(`4/0NativeCode-${slug}`);
      expect(captures[0]?.body.get("client_secret")).toBe(GOOGLE_CLIENT_SECRET);
      expect(completed.body.status).toBe("success");
      expect(completed.body.nativeAppReturn).toStrictEqual({
        platform: "android",
        attemptId: started.oauthAttemptId,
        httpsHost: new URL(APP_ORIGIN).host,
      });

      const receipt = await readCompletionReceipt(
        member,
        slug,
        started.oauthAttemptId,
      );
      expect(receipt.status).toBe(200);
      if (receipt.status === 200) {
        expect(receipt.body.connectionId).toBe(started.oauthAttemptId);
      }

      await accept(
        completeSdk(context, started.oauthAttemptId, {
          state: nativePayload.state,
          code: `4/0NativeCode-${slug}`,
        }),
        [400],
      );
    }
  });

  it("accepts Google OIDC short aliases (email, profile) and rejects partial scopes or missing refresh tokens before persisting", async () => {
    const member = newMember();

    mockGoogleOAuthEndpoints({
      expectedRedirectUri: "",
      grantedScope: YOUTUBE_EMAIL_ALIAS_SCOPES,
    });
    const aliasStart = await startAndroidGoogleOAuth(member, "youtube");
    const aliasComplete = await completeGoogleSdk(aliasStart, "4/0AliasCode");
    expect(aliasComplete.body.status).toBe("success");
    const aliasReceipt = await readCompletionReceipt(
      member,
      "youtube",
      aliasStart.oauthAttemptId,
    );
    expect(aliasReceipt.status).toBe(200);

    mockGoogleOAuthEndpoints({
      expectedRedirectUri: "",
      grantedScope: "https://www.googleapis.com/auth/userinfo.email",
    });
    const partialStart = await startAndroidGoogleOAuth(member, "youtube");
    const partialComplete = await completeGoogleSdk(
      partialStart,
      "4/0PartialCode",
    );
    expect(partialComplete.body.status).toBe("error");
    const partialReceipt = await readCompletionReceipt(
      member,
      "youtube",
      partialStart.oauthAttemptId,
    );
    expect(partialReceipt.status).toBe(404);

    mockGoogleOAuthEndpoints({
      expectedRedirectUri: "",
      grantedScope: YOUTUBE_FULL_SCOPES,
      refreshToken: null,
    });
    const noRefreshStart = await startAndroidGoogleOAuth(member, "youtube");
    const noRefreshComplete = await completeGoogleSdk(
      noRefreshStart,
      "4/0NoRefreshCode",
    );
    expect(noRefreshComplete.body.status).toBe("error");
    const noRefreshReceipt = await readCompletionReceipt(
      member,
      "youtube",
      noRefreshStart.oauthAttemptId,
    );
    expect(noRefreshReceipt.status).toBe(404);
  });

  it("enforces reconnect account identity matching and rejects mismatches without recording a receipt", async () => {
    const member = newMember();
    mockGoogleOAuthEndpoints({
      expectedRedirectUri: "",
      grantedScope:
        "https://www.googleapis.com/auth/spreadsheets https://www.googleapis.com/auth/userinfo.email",
      userId: "google-account-A",
      email: "a@example.test",
    });

    const initialStart = await startAndroidGoogleOAuth(member, "google-sheets");
    const initialDone = await completeGoogleSdk(initialStart, "4/0Initial");
    expect(initialDone.body.status).toBe("success");
    const initialReceipt = await readCompletionReceipt(
      member,
      "google-sheets",
      initialStart.oauthAttemptId,
    );
    expect(initialReceipt.status).toBe(200);
    if (initialReceipt.status !== 200) {
      throw new Error("Expected initial completion receipt");
    }
    const connectionId = initialReceipt.body.connectionId;

    mockGoogleOAuthEndpoints({
      expectedRedirectUri: "",
      grantedScope:
        "https://www.googleapis.com/auth/spreadsheets https://www.googleapis.com/auth/userinfo.email",
      userId: "google-account-B",
      email: "b@example.test",
    });
    const mismatchStart = await startAndroidGoogleOAuth(
      member,
      "google-sheets",
      {
        account: { intent: "reconnect", connectionId },
      },
    );
    const mismatchDone = await completeGoogleSdk(
      mismatchStart,
      "4/0WrongAccount",
    );
    expect(mismatchDone.body.status).toBe("error");
    const mismatchReceipt = await readCompletionReceipt(
      member,
      "google-sheets",
      mismatchStart.oauthAttemptId,
    );
    expect(mismatchReceipt.status).toBe(404);

    mockGoogleOAuthEndpoints({
      expectedRedirectUri: "",
      grantedScope:
        "https://www.googleapis.com/auth/spreadsheets https://www.googleapis.com/auth/userinfo.email",
      userId: "google-account-A",
      email: "a@example.test",
    });
    const matchingStart = await startAndroidGoogleOAuth(
      member,
      "google-sheets",
      {
        account: { intent: "reconnect", connectionId },
      },
    );
    const matchingDone = await completeGoogleSdk(
      matchingStart,
      "4/0MatchingAccount",
    );
    expect(matchingDone.body.status).toBe("success");
    const matchingReceipt = await readCompletionReceipt(
      member,
      "google-sheets",
      matchingStart.oauthAttemptId,
    );
    expect(matchingReceipt.status).toBe(200);
    if (matchingReceipt.status === 200) {
      expect(matchingReceipt.body.connectionId).toBe(connectionId);
    }
  });

  it("rejects mismatched connector slugs without consuming the state and isolates receipts by owner", async () => {
    const owner = newMember();
    const otherUser = { userId: `user_${randomUUID()}`, orgId: owner.orgId };
    mockGoogleOAuthEndpoints({
      expectedRedirectUri: "",
      grantedScope:
        "https://www.googleapis.com/auth/forms.body.readonly https://www.googleapis.com/auth/forms.responses.readonly https://www.googleapis.com/auth/userinfo.email",
    });

    const started = await startAndroidGoogleOAuth(owner, "google-forms");
    const state = requireNativeState(started);

    await accept(
      completeOAuth(
        context,
        { kind: "builtin", connectorSlug: "google-sheets" },
        { state, code: "4/0WrongSlug" },
      ),
      [400],
    );

    const ownerComplete = await completeGoogleSdk(started, "4/0OwnerCode");
    expect(ownerComplete.body.status).toBe("success");

    const ownerReceipt = await readCompletionReceipt(
      owner,
      "google-forms",
      started.oauthAttemptId,
    );
    expect(ownerReceipt.status).toBe(200);

    const otherReceipt = await readCompletionReceipt(
      otherUser,
      "google-forms",
      started.oauthAttemptId,
    );
    expect(otherReceipt.status).toBe(404);
  });

  it("supports Chrome Custom Tab fallback by starting a non-native attempt using the web redirect_uri", async () => {
    const member = newMember();
    const expectedWebRedirect = `${APP_ORIGIN}/connectors/google-sheets/callback`;
    const captures = mockGoogleOAuthEndpoints({
      expectedRedirectUri: expectedWebRedirect,
      grantedScope:
        "https://www.googleapis.com/auth/spreadsheets https://www.googleapis.com/auth/userinfo.email",
    });

    const fallbackStart = await startAndroidGoogleOAuth(
      member,
      "google-sheets",
      {
        nativeAppAuthorization: undefined,
      },
    );
    expect(fallbackStart.nativeAppAuthorization).toBeUndefined();

    const fallbackState = requireUrlState(fallbackStart.authorizationUrl);
    const callbackResponse = await accept(
      completeOAuth(
        context,
        { kind: "builtin", connectorSlug: "google-sheets" },
        { state: fallbackState, code: "4/0BrowserFallbackCode" },
      ),
      [200],
    );

    expect(captures).toHaveLength(1);
    expect(captures[0]?.body.get("redirect_uri")).toBe(expectedWebRedirect);
    expect(callbackResponse.body.status).toBe("success");
    expect(callbackResponse.body.nativeAppReturn).toStrictEqual({
      platform: "android",
      attemptId: fallbackStart.oauthAttemptId,
      httpsHost: new URL(APP_ORIGIN).host,
    });

    const receipt = await readCompletionReceipt(
      member,
      "google-sheets",
      fallbackStart.oauthAttemptId,
    );
    expect(receipt.status).toBe(200);
  });
});
