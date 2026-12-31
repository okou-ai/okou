import { createErrorResponse } from "@okouai/api-contracts/contracts/errors";
import { modelProviderAccounts } from "@okouai/db/schema/model-provider-account";
import { command } from "ccstate";
import { and, eq } from "drizzle-orm";

import { optionalEnv } from "../../lib/env";
import {
  badRequestMessage,
  notFound,
  providerUnavailable,
} from "../../lib/error";
import { now } from "../../lib/time";
import { db$ } from "../external/db";
import { settle } from "../utils";
import { loadUserFeatureSwitchContext$ } from "./feature-switches.service";
import { pollGrokCode, requestGrokCode } from "./grok-oauth";
import {
  connectedPersonalAccounts,
  storePersonalAccount$,
} from "./model-provider-account.service";
import {
  type AccountSelection,
  claimDeviceSession$,
  createDeviceSession$,
  deviceAccount,
  deviceSessionToken,
  deviceSessionTtlSeconds,
  encryptDeviceState,
  failDeviceSession$,
  loadPendingDeviceSession$,
  resumeGrokPoll$,
  stateSchemas,
} from "./model-provider-device-session.service";

interface Member {
  readonly userId: string;
  readonly orgId: string;
}

export const startGrokDeviceAuth$ = command(
  async (
    { get, set },
    member: Member,
    selection: AccountSelection,
    signal: AbortSignal,
  ) => {
    const clientId = optionalEnv("GROK_OAUTH_CLIENT_ID")?.trim();
    if (!clientId) {
      return providerUnavailable("Grok sign-in is not configured");
    }
    if (selection.mode === "reconnect") {
      const [target] = await get(db$)
        .select({ id: modelProviderAccounts.id })
        .from(modelProviderAccounts)
        .where(
          and(
            connectedPersonalAccounts(member, selection.modelProviderId),
            eq(modelProviderAccounts.type, "grok"),
          ),
        );
      signal.throwIfAborted();
      if (!target) {
        return notFound("Resource not found");
      }
    }

    const response = await settle(requestGrokCode(clientId, signal), signal);
    if (!response.ok) {
      return providerUnavailable("Failed to start Grok sign-in");
    }
    const code = response.value;
    const expiresIn = Math.min(deviceSessionTtlSeconds, code.expires_in);
    const owner = { ...member, provider: "grok" } as const;
    const encryptedProviderState = await encryptDeviceState(owner, {
      version: 1,
      type: "grok",
      ...selection,
      clientId,
      deviceCode: code.device_code,
      interval: code.interval,
    });
    signal.throwIfAborted();
    const [session] = await set(
      createDeviceSession$,
      owner,
      {
        approvalUrl: code.verification_uri,
        encryptedProviderState,
        expiresAt: new Date(now() + expiresIn * 1000),
      },
      signal,
    );
    signal.throwIfAborted();
    if (!session) {
      return providerUnavailable("Failed to create Grok sign-in session");
    }
    return {
      status: 200 as const,
      body: {
        sessionToken: deviceSessionToken(session.id),
        browserUrl: code.verification_uri,
        verificationCode: code.user_code,
        expiresIn,
        interval: code.interval,
      },
    };
  },
);

function pending(interval: number) {
  return {
    status: 200 as const,
    body: { status: "pending" as const, interval },
  };
}

export const completeGrokDeviceAuth$ = command(
  async (
    { set },
    member: Member,
    sessionToken: string,
    signal: AbortSignal,
  ) => {
    const owner = { ...member, provider: "grok" } as const;
    const loaded = await set(
      loadPendingDeviceSession$,
      owner,
      sessionToken,
      signal,
    );
    if (loaded.status === "forbidden") {
      return notFound("Resource not found");
    }
    if (loaded.status === "expired") {
      return createErrorResponse("GROK_SIGN_IN_EXPIRED", loaded.message);
    }
    if (loaded.status !== "ready") {
      return badRequestMessage(
        loaded.status === "pending"
          ? "Grok sign-in is not pending"
          : loaded.message,
      );
    }
    const parsed = stateSchemas.grok.safeParse(loaded.payload);
    if (
      !parsed.success ||
      parsed.data.clientId !== optionalEnv("GROK_OAUTH_CLIENT_ID")?.trim()
    ) {
      return badRequestMessage("Restart Grok sign-in");
    }
    const { session, updatedAt } = loaded;
    const state = parsed.data;
    const wait = Math.ceil(
      (updatedAt.getTime() + state.interval * 1000 - now()) / 1000,
    );
    if (wait > 0) {
      return pending(wait);
    }
    // Unlike Codex, a successful device poll already consumes the upstream grant.
    const claimed = await set(
      claimDeviceSession$,
      { ...session, updatedAt },
      signal,
    );
    if (!claimed) {
      return pending(state.interval);
    }
    const result = await settle(
      pollGrokCode(state.clientId, state.deviceCode, signal),
      signal,
    );
    if (!result.ok) {
      const message = "Grok sign-in failed";
      await set(failDeviceSession$, session, { message }, signal);
      return providerUnavailable(message);
    }
    if (result.value.status === "error") {
      await set(failDeviceSession$, session, result.value, signal);
      return createErrorResponse(result.value.errorKey, result.value.message);
    }
    if (result.value.status === "pending") {
      const slower = result.value.slowDown
        ? { ...state, interval: state.interval + 5 }
        : undefined;
      const resumed = await set(resumeGrokPoll$, session, slower, signal);
      return resumed
        ? pending(slower?.interval ?? state.interval)
        : badRequestMessage("Grok sign-in ended");
    }

    const featureSwitchContext = await set(
      loadUserFeatureSwitchContext$,
      member.orgId,
      member.userId,
      signal,
    );
    signal.throwIfAborted();
    const stored = await settle(
      set(
        storePersonalAccount$,
        {
          ...deviceAccount({ ...session, provider: "grok" }, state),
          authMethod: null,
          secretValues: result.value.secretValues,
          metadata: result.value.metadata,
          featureSwitchContext,
        },
        signal,
      ),
      signal,
    );
    const publication = stored.ok
      ? stored.value
      : providerUnavailable("Failed to connect Grok account");
    if ("status" in publication) {
      await set(
        failDeviceSession$,
        session,
        { message: publication.body.error.message },
        signal,
      );
      return publication;
    }
    return { status: 200 as const, body: { status: "complete" as const } };
  },
);
