import { createHash, randomBytes } from "node:crypto";
import {
  connectorOAuthCompletionContract,
  type ConnectorOAuthReturnTarget,
} from "@okouai/api-contracts/contracts/connector-oauth-completion";
import { accept, type TestContext } from "../../../../__tests__/test-context";
import { setupApp } from "../../../../__tests__/test-helpers";
import { singleton } from "../../../../lib/singleton";
import { env } from "../../../../lib/env";
import { connectorOAuthCompletionRoutes } from "../../connector-oauth-completion";

type Login = () => { readonly authorization?: string };
interface Attempt {
  readonly login: Login;
  readonly cookie?: string;
  readonly proof?: string;
}

// A test can drive several browsers and accounts concurrently. Keep the
// credentials the initiating client actually received, scoped to this case.
const attempts = singleton(() => {
  return new WeakMap<AbortSignal, Map<string, Attempt>>();
});

function origin() {
  return new URL(env("APP_URL")).origin;
}

export async function startOAuth<
  T extends { status: number; headers: Headers; body: unknown },
>(
  context: TestContext,
  start: (request: {
    readonly extraHeaders: { readonly origin: string };
    readonly completion:
      | { readonly mode: "web" }
      | { readonly mode: "native"; readonly proofHash: string };
  }) => Promise<T>,
  options: { readonly login?: Login; readonly native?: boolean } = {},
): Promise<T> {
  const proof = options.native
    ? randomBytes(32).toString("base64url")
    : undefined;
  const response = await start({
    extraHeaders: { origin: origin() },
    completion: proof
      ? {
          mode: "native",
          proofHash: createHash("sha256").update(proof).digest("hex"),
        }
      : { mode: "web" },
  });
  const { body } = response;
  if (
    response.status === 200 &&
    body &&
    typeof body === "object" &&
    "oauthAttemptId" in body &&
    typeof body.oauthAttemptId === "string"
  ) {
    const cookie = response.headers
      .getSetCookie()
      .find((value) => {
        return value.startsWith(`__Host-okou-oauth-${body.oauthAttemptId}=`);
      })
      ?.split(";")[0];
    if (!cookie && !proof) {
      throw new Error("Expected a connector proof cookie");
    }
    const clients =
      attempts().get(context.signal) ?? new Map<string, Attempt>();
    clients.set(body.oauthAttemptId, {
      login:
        options.login ??
        (() => {
          return { authorization: "Bearer clerk-session" };
        }),
      cookie,
      proof,
    });
    attempts().set(context.signal, clients);
  }
  return response;
}

function client(context: TestContext, baseUrl?: string) {
  return setupApp({ context, baseUrl, routes: connectorOAuthCompletionRoutes })(
    connectorOAuthCompletionContract,
  );
}

function session(context: TestContext, id: string) {
  const attempt = attempts().get(context.signal)?.get(id);
  if (!attempt) {
    throw new Error("No initiating client for this attempt");
  }
  return attempt;
}

function completeTicket(
  context: TestContext,
  attemptId: string,
  ticket: string,
  baseUrl?: string,
) {
  const { login, cookie, proof } = session(context, attemptId);
  return client(context, baseUrl).complete({
    headers: login(),
    extraHeaders: { origin: origin(), ...(cookie ? { cookie } : {}) },
    body: { kind: "return", attemptId, ticket, proof },
  });
}

export async function completeOAuth(
  context: TestContext,
  target: ConnectorOAuthReturnTarget,
  query: Record<string, string | undefined>,
  options: { readonly baseUrl?: string } = {},
) {
  const params: Record<string, string> = {};
  for (const [key, value] of Object.entries(query)) {
    if (value !== undefined) {
      params[key] = value;
    }
  }
  const staged = await accept(
    client(context, options.baseUrl).submitReturn({
      body: { target, query: params },
    }),
    [200, 400],
  );
  if (staged.status !== 200) {
    return staged;
  }
  return completeTicket(
    context,
    staged.body.attemptId,
    staged.body.ticket,
    options.baseUrl,
  );
}

export function completeSdk(
  context: TestContext,
  attemptId: string,
  query: Record<string, string>,
) {
  const { login, proof } = session(context, attemptId);
  if (!proof) {
    throw new Error("Expected a native SDK authorization");
  }
  return client(context).complete({
    headers: login(),
    body: { kind: "sdk", attemptId, proof, query },
  });
}

export function completeRedirect(
  context: TestContext,
  response: { readonly headers: Headers },
  attemptId: string,
  callbackUrl: string | undefined,
) {
  const url = new URL(response.headers.get("location") ?? "");
  const ticket = new URLSearchParams(url.hash.slice(1)).get("ticket");
  url.hash = "";
  if (!ticket || url.href !== callbackUrl) {
    throw new Error("Expected a ticket at the registered callback URL");
  }
  return completeTicket(context, attemptId, ticket);
}
