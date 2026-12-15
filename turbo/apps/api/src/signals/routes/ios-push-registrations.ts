import { command, type Command, type Computed } from "ccstate";
import { iosPushRegistrationsContract } from "@okouai/api-contracts/contracts/ios-push-registrations";
import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { isActiveNativePushSession$ } from "../services/native-push-session.service";
import { updateIosPushRegistration$ } from "../services/ios-push-registrations.service";
import type { RouteEntry } from "../route-entry";

export function activeAppSessionOrForbidden(auth: {
  readonly tokenType: string;
  readonly userId: string;
  readonly sessionId?: string | null;
}) {
  if (auth.tokenType !== "session" || !auth.sessionId) {
    return {
      ok: false as const,
      response: {
        status: 403 as const,
        body: {
          error: {
            code: "FORBIDDEN",
            message: "An active app session is required",
          },
        },
      },
    };
  }
  return { ok: true as const, userId: auth.userId, sessionId: auth.sessionId };
}

export function createNativePushRegistrationHandler<
  TBody,
  TError,
  TBinding,
  TSuccess,
>(args: {
  readonly body$: Computed<
    Promise<
      | { readonly ok: true; readonly data: TBody }
      | { readonly ok: false; readonly response: TError }
    >
  >;
  readonly enabled: boolean;
  readonly toBinding: (
    data: TBody,
    session: { readonly userId: string; readonly sessionId: string },
  ) => TBinding;
  readonly update$: Command<Promise<boolean>, [TBinding, AbortSignal]>;
  readonly onUpdated: TSuccess;
}) {
  return command(async ({ get, set }, signal: AbortSignal) => {
    const session = activeAppSessionOrForbidden(get(authContext$));
    if (!session.ok) {
      return session.response;
    }
    const body = await get(args.body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    if (
      args.enabled &&
      !(await set(
        isActiveNativePushSession$,
        { userId: session.userId, sessionId: session.sessionId },
        signal,
      ))
    ) {
      return {
        status: 401 as const,
        body: {
          error: {
            code: "UNAUTHORIZED",
            message: "Session is no longer active",
          },
        },
      };
    }
    const updated = await set(
      args.update$,
      args.toBinding(body.data, session),
      signal,
    );
    signal.throwIfAborted();
    return updated
      ? args.onUpdated
      : {
          status: 409 as const,
          body: {
            error: {
              code: "CONFLICT",
              message: "A newer installation binding already exists",
            },
          },
        };
  });
}

function updateRegistration(enabled: boolean) {
  return createNativePushRegistrationHandler({
    body$: bodyResultOf(
      enabled
        ? iosPushRegistrationsContract.register
        : iosPushRegistrationsContract.unregister,
    ),
    enabled,
    update$: updateIosPushRegistration$,
    toBinding: (data, session) => {
      return {
        ...data,
        deviceToken: "deviceToken" in data ? data.deviceToken : "",
        environment: "environment" in data ? data.environment : "production",
        userId: session.userId,
        sessionId: session.sessionId,
        enabled,
      };
    },
    onUpdated: { status: 200 as const, body: { success: true as const } },
  });
}

export const iosPushRegistrationsRoutes: readonly RouteEntry[] = [
  {
    route: iosPushRegistrationsContract.register,
    handler: authRoute({}, updateRegistration(true)),
  },
  {
    route: iosPushRegistrationsContract.unregister,
    handler: authRoute({}, updateRegistration(false)),
  },
];
