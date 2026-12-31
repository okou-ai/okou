import { randomBytes } from "node:crypto";

import { isOAuthProviderHttpError } from "@okouai/connectors/auth-providers/oauth/error";
import { command } from "ccstate";

import { badRequestMessage } from "../../lib/error";
import { nowDate } from "../../lib/time";
import {
  safeSync,
  settle,
  settleIncludingAbort,
  withAsyncCleanup,
} from "../utils";
import {
  antigravityApprovalUrl,
  googleErrorMessage,
  importAntigravityAccount$,
  parseGoogleInput,
} from "./antigravity-device-auth.service";
import { antigravityOAuthClient } from "./antigravity-oauth-client";
import {
  claudeCodeApprovalUrl,
  exchangeClaudeCodeAuthorizationCode,
  importClaudeCodeOAuthToken$,
  parseClaudeCodeInput,
} from "./claude-code-device-auth.service";
import { importCodexAuthJson$ } from "./codex-auth-json-paste-handler";
import {
  authJsonFromTokens,
  CODEX_DEVICE_AUTH_VERIFICATION_URL,
  exchangeOpenAiAuthorizationCode,
  pollOpenAiDeviceToken,
  requestOpenAiDeviceUserCode,
} from "./codex-device-auth.service";
import { userFeatureSwitchContext } from "./feature-switches.service";
import {
  type AccountSelection,
  awaitDeviceApproval$,
  cancelAbortedDeviceSession$,
  claimDeviceSession$,
  createDeviceSession$,
  type DeviceAccount,
  deviceAccount,
  type DeviceOwner,
  type DeviceSession,
  deviceSessionToken,
  deviceSessionTtlSeconds,
  encryptDeviceState,
  failDeviceSession$,
  loadPendingDeviceSession$,
  sessionLabel,
  stateSchemas,
} from "./model-provider-device-session.service";

function pkce() {
  return {
    codeVerifier: randomBytes(32).toString("base64url"),
    state: randomBytes(32).toString("base64url"),
  };
}

function errorMessage(error: unknown, fallback: string) {
  return error instanceof Error ? error.message : fallback;
}

async function codexApproval(signal: AbortSignal) {
  const result = await settle(requestOpenAiDeviceUserCode(signal), signal);
  signal.throwIfAborted();
  if (!result.ok) {
    return {
      ok: false as const,
      message: errorMessage(result.error, "Codex device code request failed"),
    };
  }
  if ("status" in result.value) {
    return { ok: false, ...result.value } as const;
  }
  const { deviceAuthId, userCode, interval } = result.value;
  return {
    ok: true,
    browserUrl: CODEX_DEVICE_AUTH_VERIFICATION_URL,
    state: { type: "codex", deviceAuthId, userCode },
    instructions: { verificationCode: userCode, interval },
  } as const;
}

function claudeApproval() {
  const proof = pkce();
  return {
    ok: true,
    browserUrl: claudeCodeApprovalUrl(proof),
    state: { type: "claude-code", ...proof },
    instructions: {},
  } as const;
}

const initializeApproval$ = command(
  async (
    { set },
    session: DeviceSession,
    selection: AccountSelection,
    signal: AbortSignal,
  ) => {
    const approval =
      session.provider === "codex"
        ? await codexApproval(signal)
        : claudeApproval();
    if (!approval.ok) {
      return await set(failDeviceSession$, session, approval, signal);
    }
    const updated = await settle(
      set(awaitDeviceApproval$, session, approval.browserUrl, {
        version: 1,
        scope: "personal",
        ...selection,
        ...approval.state,
      }),
      signal,
    );
    signal.throwIfAborted();
    if (!updated.ok) {
      if (session.provider === "codex") {
        return {
          status: "error",
          message: errorMessage(
            updated.error,
            "Codex device auth session changed",
          ),
        } as const;
      }
      return await set(
        failDeviceSession$,
        session,
        {
          message: errorMessage(
            updated.error,
            "Claude Code device auth session failed",
          ),
        },
        signal,
      );
    }
    const expiresIn = Math.max(
      1,
      Math.ceil((updated.value.getTime() - nowDate().getTime()) / 1000),
    );
    return {
      status: "pending",
      type: session.provider,
      scope: "personal",
      sessionToken: deviceSessionToken(session.id),
      browserUrl: approval.browserUrl,
      expiresIn,
      ...approval.instructions,
    } as const;
  },
);

export const startDeviceAuth$ = command(
  async (
    { set },
    owner: DeviceOwner & { readonly provider: DeviceCompletion["provider"] },
    selection: AccountSelection,
    signal: AbortSignal,
  ) => {
    if (owner.provider === "antigravity") {
      const client = antigravityOAuthClient();
      if (!client) {
        return {
          status: "error",
          message: "Google AI sign-in is not configured",
        } as const;
      }
      // Google prepares the redirect before superseding the previous sign-in.
      const proof = pkce();
      const browserUrl = antigravityApprovalUrl({
        clientId: client.clientId,
        ...proof,
      });
      const encryptedProviderState = await encryptDeviceState(owner, {
        version: 1,
        ...selection,
        ...proof,
      });
      signal.throwIfAborted();
      const [session] = await set(
        createDeviceSession$,
        owner,
        { approvalUrl: browserUrl, encryptedProviderState },
        signal,
      );
      signal.throwIfAborted();
      if (!session) {
        throw new Error("Failed to create Google AI sign-in session");
      }
      return {
        status: "pending",
        type: owner.provider,
        sessionToken: deviceSessionToken(session.id),
        browserUrl,
        expiresIn: deviceSessionTtlSeconds,
      } as const;
    }
    const [created] = await set(createDeviceSession$, owner, null, signal);
    if (!created) {
      throw new Error(`Failed to create ${sessionLabel[owner.provider]}`);
    }
    const session = { ...owner, id: created.id };
    if (signal.aborted) {
      await set(cancelAbortedDeviceSession$, session);
      signal.throwIfAborted();
    }
    // Observe cancellation immediately, then join the cleanup before the
    // device session leaves its request.
    let cleanup: Promise<unknown> | undefined;
    const cancel = () => {
      cleanup = settleIncludingAbort(set(cancelAbortedDeviceSession$, session));
    };
    signal.addEventListener("abort", cancel, { once: true });
    return await withAsyncCleanup(
      () => {
        return set(initializeApproval$, session, selection, signal);
      },
      async () => {
        signal.removeEventListener("abort", cancel);
        await cleanup;
      },
    );
  },
);

export type DeviceCompletion =
  | { readonly provider: "codex"; readonly sessionToken: string }
  | {
      readonly provider: "claude-code" | "antigravity";
      readonly sessionToken: string;
      readonly authorizationCode: string;
    };

async function deviceGrant(
  input: DeviceCompletion,
  payload: unknown,
  signal: AbortSignal,
) {
  if (input.provider === "codex") {
    const state = stateSchemas.codex.safeParse(payload);
    if (!state.success) {
      return {
        status: "error",
        message: "Codex device auth session state is invalid",
      } as const;
    }
    const { deviceAuthId, userCode } = state.data;
    const result = await pollOpenAiDeviceToken(
      { deviceAuthId, userCode },
      signal,
    );
    signal.throwIfAborted();
    if (result.status === "pending") {
      return { status: "pending", errorMessage: null } as const;
    }
    if (result.status === "error") {
      return { ...result, status: "failed" } as const;
    }
    return {
      status: "approved",
      provider: input.provider,
      selection: state.data,
      authorizationCode: result.authorizationCode,
      codeVerifier: result.codeVerifier,
    } as const;
  }

  const state = stateSchemas[input.provider].safeParse(payload);
  if (!state.success) {
    const message =
      input.provider === "antigravity"
        ? "Sign-in session state is invalid"
        : "Claude Code device auth session state is invalid";
    return { status: "error", message } as const;
  }
  const { state: expectedState, codeVerifier } = state.data;
  const code = safeSync(() => {
    return input.provider === "antigravity"
      ? parseGoogleInput(input.authorizationCode, expectedState)
      : parseClaudeCodeInput({ raw: input.authorizationCode, expectedState });
  });
  if ("error" in code) {
    const message =
      input.provider === "antigravity"
        ? googleErrorMessage(code.error, "Invalid authorization code")
        : errorMessage(code.error, "Invalid Claude Code authorization code");
    return { status: "invalid_token", message } as const;
  }
  return {
    status: "approved",
    provider: input.provider,
    selection: state.data,
    authorizationCode: code.ok,
    codeVerifier,
    state: expectedState,
  } as const;
}

const importCodexAccount$ = command(
  async (
    { get, set },
    account: DeviceAccount,
    rawAuthJson: string,
    signal: AbortSignal,
  ) => {
    const featureSwitchContext = await get(
      userFeatureSwitchContext(account.orgId, account.userId),
    );
    signal.throwIfAborted();
    const imported = await set(
      importCodexAuthJson$,
      { ...account, rawAuthJson, featureSwitchContext },
      signal,
    );
    if ("status" in imported && imported.status === 409) {
      // Device sign-in has always surfaced an account conflict as unavailable.
      return {
        message: "Codex login token import returned an unexpected response",
      };
    }
    return imported;
  },
);

type Grant = Extract<
  Awaited<ReturnType<typeof deviceGrant>>,
  { status: "approved" }
>;

async function exchangeGrant(grant: Grant, signal: AbortSignal) {
  if (grant.provider === "codex") {
    const tokens = await exchangeOpenAiAuthorizationCode(grant, signal);
    if ("status" in tokens) {
      return tokens;
    }
    return {
      provider: grant.provider,
      rawAuthJson: authJsonFromTokens(tokens),
    } as const;
  }
  const { accessToken } = await exchangeClaudeCodeAuthorizationCode(
    grant,
    signal,
  );
  return { provider: grant.provider, accessToken } as const;
}

const importDeviceAccount$ = command(
  async (
    { set },
    account: DeviceAccount,
    grant: Grant,
    signal: AbortSignal,
  ) => {
    if (grant.provider === "antigravity") {
      return await set(
        importAntigravityAccount$,
        account,
        grant.authorizationCode,
        grant.codeVerifier,
        signal,
      );
    }
    const name = grant.provider === "codex" ? "Codex" : "Claude Code";
    const tokens = await settle(exchangeGrant(grant, signal), signal);
    signal.throwIfAborted();
    if (!tokens.ok) {
      if (
        grant.provider === "claude-code" &&
        isOAuthProviderHttpError(tokens.error) &&
        tokens.error.status === 400 &&
        tokens.error.oauthError === "invalid_grant"
      ) {
        return badRequestMessage(
          "The Claude Code authorization code is invalid or expired. Start sign-in again.",
        );
      }
      return {
        message: errorMessage(
          tokens.error,
          `${name} device auth token exchange failed`,
        ),
      };
    }
    if ("status" in tokens.value) {
      return tokens.value;
    }
    const imported = await settle(
      tokens.value.provider === "codex"
        ? set(importCodexAccount$, account, tokens.value.rawAuthJson, signal)
        : set(
            importClaudeCodeOAuthToken$,
            account,
            tokens.value.accessToken,
            signal,
          ),
      signal,
    );
    signal.throwIfAborted();
    return imported.ok
      ? imported.value
      : {
          message: errorMessage(
            imported.error,
            `${name} device auth import failed`,
          ),
        };
  },
);

export const completeDeviceAuth$ = command(
  async (
    { set },
    member: Pick<DeviceOwner, "orgId" | "userId">,
    input: DeviceCompletion,
    signal: AbortSignal,
  ) => {
    const { provider, sessionToken } = input;
    const loaded = await set(
      loadPendingDeviceSession$,
      { ...member, provider },
      sessionToken,
      signal,
    );
    if (loaded.status !== "ready") {
      return loaded;
    }
    const { session, payload } = loaded;
    const grant = await deviceGrant(input, payload, signal);
    signal.throwIfAborted();
    if (grant.status === "failed") {
      return await set(failDeviceSession$, session, grant, signal);
    }
    if (grant.status !== "approved") {
      return grant;
    }

    // Pending polls and correctable pasted codes must leave the session open.
    const claimed = await set(claimDeviceSession$, session, signal);
    if (!claimed) {
      switch (provider) {
        case "codex": {
          return { status: "pending", errorMessage: null } as const;
        }
        case "claude-code": {
          return {
            status: "invalid_token",
            message: "Claude Code device auth session is already completing",
          } as const;
        }
        case "antigravity": {
          return {
            status: "session_ended",
            message: "Sign-in is already completing",
          } as const;
        }
      }
    }
    const imported = await set(
      importDeviceAccount$,
      deviceAccount({ ...session, provider }, grant.selection),
      grant,
      signal,
    );
    signal.throwIfAborted();
    if ("message" in imported) {
      return await set(failDeviceSession$, session, imported, signal);
    }
    if ("status" in imported) {
      const { message } = imported.body.error;
      await set(failDeviceSession$, session, { message }, signal);
      if (provider === "antigravity" && imported.status === 400) {
        return { status: "session_ended", message } as const;
      }
      return { status: "auth_error", response: imported } as const;
    }
    return {
      status: "complete",
      provider: imported.provider,
      created: imported.created,
    } as const;
  },
);
