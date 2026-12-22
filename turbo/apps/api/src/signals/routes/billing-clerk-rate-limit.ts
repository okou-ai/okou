import { HolidayCheckoutConflict } from "../services/christmas-offer";
import type {
  AppRoute,
  SchemaOutput,
} from "@okouai/api-contracts/contracts/trpc-contract";
import { command, type Command } from "ccstate";

import { billingRedirectAllowed } from "../../lib/billing-redirect";
import { optionalEnv } from "../../lib/env";
import {
  badRequestMessage,
  conflict,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { setResHeader$ } from "../context/hono";
import { bodyResultOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import { BillingClerkReadRateLimitError } from "../services/billing-clerk-directory.service";
import { settle } from "../utils";

export function billingAdminRequired(
  message = "Only org admins can manage billing",
) {
  return Object.freeze({
    status: 403 as const,
    body: Object.freeze({
      error: Object.freeze({
        message,
        code: "FORBIDDEN",
      }),
    }),
  });
}

export function stripeBillingAdminRoute<T>(
  handler$: Command<Promise<T>, [AbortSignal]>,
  options?: {
    readonly requiredCapability?: Parameters<
      typeof authRoute
    >[0]["requiredCapability"];
    readonly adminMessage?: string;
    readonly rateLimitClerk?: boolean;
  },
): Command<Promise<unknown>, [AbortSignal]> {
  const forbidden = billingAdminRequired(options?.adminMessage);
  const guarded$ = command(async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    if (auth.orgRole !== "admin") {
      return forbidden;
    }
    signal.throwIfAborted();
    return await set(handler$, signal);
  });
  const authed$ = authRoute(
    {
      requireOrganization: true,
      missingOrganizationStatus: 401,
      ...(options?.requiredCapability
        ? { requiredCapability: options.requiredCapability }
        : {}),
    },
    options?.rateLimitClerk ? withBillingClerkRateLimit(guarded$) : guarded$,
  );
  return command(async ({ set }, signal: AbortSignal) => {
    if (!optionalEnv("STRIPE_SECRET_KEY")) {
      return providerUnavailable("Billing not configured");
    }
    return await set(authed$, signal);
  });
}

type RouteWithBody = AppRoute & { readonly body: unknown };
type InferRouteBody<R> = R extends { readonly body: infer S }
  ? SchemaOutput<S>
  : never;
type OrgAuth = ReturnType<(typeof organizationAuthContext$)["read"]>;

export function stripeBillingAdminJsonRoute<R extends RouteWithBody, T>(
  route: R,
  handler$: Command<
    Promise<T>,
    [
      ctx: {
        readonly auth: OrgAuth;
        readonly body: InferRouteBody<R>;
      },
      signal: AbortSignal,
    ]
  >,
  options?: Parameters<typeof stripeBillingAdminRoute>[1],
): RouteEntry {
  return {
    route,
    handler: stripeBillingAdminRoute(
      command(async ({ get, set }, signal: AbortSignal) => {
        const auth = get(organizationAuthContext$);
        const bodyResult = await get(bodyResultOf(route));
        signal.throwIfAborted();
        if (!bodyResult.ok) {
          return bodyResult.response;
        }
        const result = await settle(
          set(handler$, { auth, body: bodyResult.data }, signal),
          signal,
        );
        if (result.ok) {
          return result.value;
        }
        if (result.error instanceof HolidayCheckoutConflict) {
          return conflict(result.error.message);
        }
        throw result.error;
      }),
      options,
    ),
  };
}

export function billingPreviewReturnUrlError(
  previewEnabled: boolean,
  returnUrl: string | undefined,
) {
  if (previewEnabled && (!returnUrl || !billingRedirectAllowed(returnUrl))) {
    return badRequestMessage(
      "returnUrl must match the platform origin for in-app billing",
    );
  }
  return null;
}

export function statusErrorResponse<K extends string>(
  status: K,
  errors: Readonly<Record<K, readonly [400 | 404 | 409, string]>>,
) {
  const [code, message] = errors[status];
  if (code === 404) {
    return notFound(message);
  }
  return code === 409 ? conflict(message) : badRequestMessage(message);
}

const billingClerkUnavailable$ = command(
  ({ set }, retryAfterSeconds: number) => {
    set(setResHeader$, "Retry-After", String(retryAfterSeconds));
    set(setResHeader$, "Cache-Control", "no-store");
    return providerUnavailable(
      "Billing organization members are temporarily unavailable",
    );
  },
);

export function withBillingClerkRateLimit<T>(
  handler$: Command<Promise<T>, [AbortSignal]>,
): Command<Promise<T | ReturnType<typeof providerUnavailable>>, [AbortSignal]> {
  return command(async ({ set }, signal: AbortSignal) => {
    const result = await settle(set(handler$, signal), signal);
    if (result.ok) {
      return result.value;
    }
    if (!(result.error instanceof BillingClerkReadRateLimitError)) {
      throw result.error;
    }
    return set(billingClerkUnavailable$, result.error.retryAfterSeconds);
  });
}
