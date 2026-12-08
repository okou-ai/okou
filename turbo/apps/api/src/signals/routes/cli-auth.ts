import { randomInt } from "node:crypto";

import {
  cliAuthApproveContract,
  cliAuthDeviceContract,
  cliAuthTokenContract,
} from "@okouai/api-contracts/contracts/cli-auth";
import { deviceCodes } from "@okouai/db/schema/device-codes";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";

import { authContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { writeDb$ } from "../external/db";
import { nowDate } from "../../lib/time";
import type { RouteEntry } from "../route-entry";
import { issueCliToken$ } from "../services/cli-auth.service";
import {
  updateUserPreferences$,
  userPreferences,
} from "../services/user-data.service";
import { isValidTimeZone } from "../utils";

const DEVICE_CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";
const DEVICE_CODE_EXPIRES_IN_SECONDS = 900;
const DEVICE_CODE_POLL_INTERVAL_SECONDS = 5;

function generateDeviceCode(): string {
  const chars = Array.from({ length: 8 }, () => {
    return DEVICE_CODE_CHARS[randomInt(DEVICE_CODE_CHARS.length)];
  });
  return `${chars.slice(0, 4).join("")}-${chars.slice(4).join("")}`;
}

function oauthError(
  status: 400 | 202 | 500,
  error: string,
  errorDescription: string,
) {
  return {
    status,
    body: { error, error_description: errorDescription },
  };
}

const tokenBody$ = bodyResultOf(cliAuthTokenContract.exchange);
const approveBody$ = bodyResultOf(cliAuthApproveContract.approve);

const createDeviceInner$ = command(async ({ set }, signal: AbortSignal) => {
  const writeDb = set(writeDb$);
  const deviceCode = generateDeviceCode();
  const now = nowDate();
  const expiresAt = new Date(
    now.getTime() + DEVICE_CODE_EXPIRES_IN_SECONDS * 1000,
  );

  await writeDb.insert(deviceCodes).values({
    code: deviceCode,
    status: "pending",
    expiresAt,
    createdAt: now,
    updatedAt: now,
  });
  signal.throwIfAborted();

  return {
    status: 200 as const,
    body: {
      device_code: deviceCode,
      user_code: deviceCode,
      verification_path: "/cli-auth",
      expires_in: DEVICE_CODE_EXPIRES_IN_SECONDS,
      interval: DEVICE_CODE_POLL_INTERVAL_SECONDS,
    },
  };
});

const exchangeTokenInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const bodyResult = await get(tokenBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return oauthError(
        400,
        "invalid_request",
        bodyResult.response.body.error.message,
      );
    }

    const writeDb = set(writeDb$);
    const deviceCode = bodyResult.data.device_code;
    const [session] = await writeDb
      .select({
        status: deviceCodes.status,
        userId: deviceCodes.userId,
        orgId: deviceCodes.orgId,
        expiresAt: deviceCodes.expiresAt,
      })
      .from(deviceCodes)
      .where(eq(deviceCodes.code, deviceCode))
      .limit(1);
    signal.throwIfAborted();

    if (!session) {
      return oauthError(400, "invalid_request", "Invalid device code");
    }

    if (nowDate() > session.expiresAt) {
      return oauthError(400, "expired_token", "The device code has expired");
    }

    switch (session.status) {
      case "pending": {
        return oauthError(
          202,
          "authorization_pending",
          "The user has not yet completed authorization in the browser",
        );
      }
      case "denied": {
        await writeDb
          .delete(deviceCodes)
          .where(eq(deviceCodes.code, deviceCode));
        signal.throwIfAborted();
        return oauthError(
          400,
          "access_denied",
          "The user denied the authorization request",
        );
      }
      case "authenticated": {
        if (!session.userId || !session.orgId) {
          return oauthError(
            500,
            "server_error",
            "Authenticated device code is missing user or organization identity",
          );
        }

        const scope = bodyResult.data.scope ?? "cli";
        const issued = await set(
          issueCliToken$,
          {
            userId: session.userId,
            orgId: session.orgId,
            name:
              scope === "desktop-host"
                ? "Okou Gateway Device Host"
                : "CLI Device Flow Authentication",
            scope,
          },
          signal,
        );
        signal.throwIfAborted();

        await writeDb
          .delete(deviceCodes)
          .where(eq(deviceCodes.code, deviceCode));
        signal.throwIfAborted();

        return {
          status: 200 as const,
          body: {
            access_token: issued.token,
            token_type: "Bearer" as const,
            expires_in: issued.expiresIn,
          },
        };
      }
      default: {
        return oauthError(500, "server_error", "Unknown device code status");
      }
    }
  },
);

function approveError(error: string) {
  return { status: 400 as const, body: { success: false as const, error } };
}

const approveDeviceInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const bodyResult = await get(approveBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return approveError(bodyResult.response.body.error.message);
    }

    const auth = get(authContext$);
    const normalizedCode = bodyResult.data.device_code
      .replace(/\s/g, "")
      .toUpperCase();
    const writeDb = set(writeDb$);
    const [session] = await writeDb
      .select({ expiresAt: deviceCodes.expiresAt })
      .from(deviceCodes)
      .where(
        and(
          eq(deviceCodes.code, normalizedCode),
          eq(deviceCodes.status, "pending"),
        ),
      )
      .limit(1);
    signal.throwIfAborted();

    if (!session) {
      return approveError("Invalid or expired device code");
    }

    if (nowDate() > session.expiresAt) {
      return approveError("Device code has expired");
    }

    const timestamp = nowDate();
    await writeDb
      .update(deviceCodes)
      .set({
        status: "authenticated",
        userId: auth.userId,
        orgId: auth.orgId ?? null,
        updatedAt: timestamp,
      })
      .where(
        and(
          eq(deviceCodes.code, normalizedCode),
          eq(deviceCodes.status, "pending"),
        ),
      );
    signal.throwIfAborted();

    if (bodyResult.data.timezone && auth.orgId) {
      const preferences = await get(
        userPreferences({ orgId: auth.orgId, userId: auth.userId }),
      );
      signal.throwIfAborted();

      if (
        preferences.timezone === null &&
        isValidTimeZone(bodyResult.data.timezone)
      ) {
        await set(
          updateUserPreferences$,
          {
            orgId: auth.orgId,
            userId: auth.userId,
            preferences: { timezone: bodyResult.data.timezone },
          },
          signal,
        );
      }
    }

    return { status: 200 as const, body: { success: true as const } };
  },
);

const approveDeviceWithSessionAuth$ = authRoute(
  { accept: ["session"] },
  approveDeviceInner$,
);

export const cliAuthRoutes: readonly RouteEntry[] = [
  { route: cliAuthDeviceContract.create, handler: createDeviceInner$ },
  { route: cliAuthTokenContract.exchange, handler: exchangeTokenInner$ },
  {
    route: cliAuthApproveContract.approve,
    handler: approveDeviceWithSessionAuth$,
  },
];
