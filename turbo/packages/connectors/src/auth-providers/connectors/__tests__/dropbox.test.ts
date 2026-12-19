import { describe, expect, it } from "vitest";
import { HttpResponse, http } from "msw";

import { server } from "../../__tests__/test-server";
import { exchangeDropboxCode } from "../dropbox/oauth";
import { authCodeGrantFixture } from "./auth-code-grant-fixture";

describe("connector/providers/dropbox", () => {
  it("omits redirect_uri when exchanging an Android PKCE code with empty redirectUri", async () => {
    const bodies: URLSearchParams[] = [];
    server.use(
      http.post(
        "https://api.dropboxapi.com/oauth2/token",
        async ({ request }) => {
          bodies.push(new URLSearchParams(await request.text()));
          return HttpResponse.json({
            access_token: "dropbox-access-token",
            refresh_token: "dropbox-refresh-token",
            expires_in: 14_400,
            scope: "files.metadata.read files.content.read",
          });
        },
      ),
      http.post(
        "https://api.dropboxapi.com/2/users/get_current_account",
        () => {
          return HttpResponse.json({
            account_id: "dbid:android-user",
            name: { display_name: "Android User" },
            email: "android@example.com",
          });
        },
      ),
    );

    const result = await exchangeDropboxCode(
      authCodeGrantFixture(["files.metadata.read", "files.content.read"]),
      "dropbox-client-id",
      "dropbox-client-secret",
      "pkce-auth-code",
      "",
      "pkce-code-verifier",
    );

    expect(bodies).toHaveLength(1);
    expect(bodies[0]?.get("client_id")).toBe("dropbox-client-id");
    expect(bodies[0]?.get("client_secret")).toBe("dropbox-client-secret");
    expect(bodies[0]?.get("code")).toBe("pkce-auth-code");
    expect(bodies[0]?.get("code_verifier")).toBe("pkce-code-verifier");
    expect(bodies[0]?.get("grant_type")).toBe("authorization_code");
    expect(bodies[0]?.has("redirect_uri")).toBe(false);
    expect(result).toMatchObject({
      accessToken: "dropbox-access-token",
      refreshToken: "dropbox-refresh-token",
      expiresIn: 14_400,
      userInfo: {
        id: "dbid:android-user",
        username: "Android User",
        email: "android@example.com",
      },
    });
  });

  it("includes redirect_uri when exchanging web or iOS authorization codes", async () => {
    const bodies: URLSearchParams[] = [];
    server.use(
      http.post(
        "https://api.dropboxapi.com/oauth2/token",
        async ({ request }) => {
          bodies.push(new URLSearchParams(await request.text()));
          return HttpResponse.json({
            access_token: "dropbox-access-token",
            refresh_token: "dropbox-refresh-token",
            expires_in: 14_400,
          });
        },
      ),
      http.post(
        "https://api.dropboxapi.com/2/users/get_current_account",
        () => {
          return HttpResponse.json({
            account_id: "dbid:ios-user",
            name: { display_name: "iOS User" },
            email: "ios@example.com",
          });
        },
      ),
    );

    await exchangeDropboxCode(
      authCodeGrantFixture(["files.metadata.read"]),
      "dropbox-client-id",
      "dropbox-client-secret",
      "ios-auth-code",
      "db-dropbox-client-id://2/token",
      "pkce-code-verifier",
    );

    expect(bodies).toHaveLength(1);
    expect(bodies[0]?.get("redirect_uri")).toBe(
      "db-dropbox-client-id://2/token",
    );
    expect(bodies[0]?.get("code_verifier")).toBe("pkce-code-verifier");
  });
});
