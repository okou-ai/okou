import { OAuth2Client } from "google-auth-library";

import { optionalEnv } from "../../lib/env";
import { tapError } from "../utils";

export type GooglePubSubResult =
  | {
      readonly kind: "ok";
      readonly watchStates: number;
      readonly dispatched: number;
      readonly duplicates: number;
    }
  | { readonly kind: "unauthorized" }
  | { readonly kind: "bad_request"; readonly message: string }
  | { readonly kind: "config_error"; readonly message: string }
  | { readonly kind: "run_error"; readonly message: string };

const pushSources = {
  gmail: {
    name: "Gmail",
    audience: "GMAIL_PUBSUB_PUSH_AUDIENCE",
    email: "GMAIL_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  },
  forms: {
    name: "Google Forms",
    audience: "GOOGLE_FORMS_PUBSUB_PUSH_AUDIENCE",
    email: "GOOGLE_FORMS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  },
  workspace: {
    name: "Google Workspace Events",
    audience: "GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_AUDIENCE",
    email: "GOOGLE_WORKSPACE_EVENTS_PUBSUB_PUSH_SERVICE_ACCOUNT_EMAIL",
  },
} as const;

async function verifiedEmail(
  idToken: string,
  audience: string,
  signal: AbortSignal,
): Promise<string | undefined> {
  const ticket = await new OAuth2Client().verifyIdToken({ idToken, audience });
  signal.throwIfAborted();
  const payload = ticket.getPayload();
  return payload?.email_verified === true ? payload.email : undefined;
}

export async function verifyGooglePubSubPush(
  source: keyof typeof pushSources,
  authorization: string | null,
  signal: AbortSignal,
): Promise<
  | { readonly kind: "ok" }
  | { readonly kind: "unauthorized" }
  | { readonly kind: "config_error"; readonly message: string }
> {
  const settings = pushSources[source];
  const audience = optionalEnv(settings.audience);
  const expectedEmail = optionalEnv(settings.email);
  if (!audience || !expectedEmail) {
    return {
      kind: "config_error",
      message: `${settings.name} Pub/Sub push OIDC env vars are not configured`,
    };
  }
  if (!authorization?.startsWith("Bearer ")) {
    return { kind: "unauthorized" };
  }
  const email = await tapError(
    verifiedEmail(authorization.slice("Bearer ".length), audience, signal),
  );
  signal.throwIfAborted();
  return email === expectedEmail ? { kind: "ok" } : { kind: "unauthorized" };
}
