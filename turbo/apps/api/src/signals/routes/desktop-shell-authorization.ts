import { command, computed } from "ccstate";
import {
  desktopShellAuthorizationContract as contract,
  type DesktopShellAuthorization,
} from "@okouai/api-contracts/contracts/desktop-shell-authorization";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { isFeatureEnabled } from "@okouai/core/feature-switch";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import { publishUserSignal } from "../external/realtime";
import { createUserFeatureSwitchContext } from "../services/feature-switches.service";
import {
  createDesktopShellAuthorization$,
  readDesktopShellAuthorization$,
  approveDesktopShellAuthorization$,
  retireDesktopShellAuthorization$,
} from "../services/desktop-shell-authorization.service";
import type { RouteEntry } from "../route-entry";

function error<T extends 400 | 403 | 404 | 409 | 410>(
  status: T,
  code: string,
  message: string,
) {
  return { status, body: { error: { code, message } } };
}

const shellFeatures$ = createUserFeatureSwitchContext(organizationAuthContext$);
const shellAuthorizationMode$ = computed(async (get) => {
  const context = await get(shellFeatures$);
  if (!isFeatureEnabled(FeatureSwitchKey.DesktopShell, context)) {
    return "disabled";
  }
  return isFeatureEnabled(FeatureSwitchKey.RemoteDevices, context)
    ? "device"
    : "legacy";
});
const disabled = error(403, "FORBIDDEN", "Desktop Shell is disabled");
const unavailable = error(404, "NOT_FOUND", "Shell authorization not found");
const deviceAccessRequired = error(
  409,
  "REMOTE_DEVICE_ACCESS_REQUIRED",
  "Shell uses Remote Device access. Find the Desktop connection with okou remote list --json. If access is needed, run okou remote request-access <device-id> --reason <purpose>. Pass the Desktop connection ID as --connection-id to Shell commands.",
);
const createBody$ = bodyResultOf(contract.create);
const params$ = pathParamsOf(contract.get);

const create$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const mode = await get(shellAuthorizationMode$);
  signal.throwIfAborted();
  if (mode === "disabled") {
    return disabled;
  }
  if (mode === "device") {
    return deviceAccessRequired;
  }
  const body = await get(createBody$);
  signal.throwIfAborted();
  if (!body.ok) {
    return body.response;
  }
  const requestedHostId = body.data.hostId?.toLowerCase();
  const target =
    auth.tokenType === "agent" ? auth.computerUseHostId : undefined;
  if (requestedHostId !== undefined && requestedHostId !== target) {
    return error(
      403,
      "SHELL_CONTEXT_UNSUPPORTED",
      "The requested Desktop does not match this Run's computer. To use a different Desktop, select it in this Web Chat and start a new Run before requesting Shell access.",
    );
  }
  if (auth.tokenType !== "agent" || !target) {
    return error(
      403,
      "SHELL_CONTEXT_UNSUPPORTED",
      "Select a computer for this chat before starting a new Run",
    );
  }
  const id = await set(
    createDesktopShellAuthorization$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      runId: auth.runId,
      computerUseHostId: target,
      reason: body.data.reason,
    },
    signal,
  );
  if (!id) {
    return error(
      409,
      "CONFLICT",
      "Request Shell access from the current Web Chat. If you changed the selected Desktop, start a new Run before requesting Shell access.",
    );
  }
  const result = await set(readDesktopShellAuthorization$, auth, id, signal);
  if (!result) {
    return unavailable;
  }
  await publishUserSignal([auth.userId], "desktopShellAuthorizationChanged");
  signal.throwIfAborted();
  return { status: 200 as const, body: result.authorization };
});

const read$ = command(async ({ get, set }, signal: AbortSignal) => {
  const mode = await get(shellAuthorizationMode$);
  signal.throwIfAborted();
  if (mode !== "legacy") {
    return mode === "disabled" ? disabled : unavailable;
  }
  const result = await set(
    readDesktopShellAuthorization$,
    get(organizationAuthContext$),
    get(params$).id,
    signal,
  );
  return result
    ? { status: 200 as const, body: result.authorization }
    : unavailable;
});

const retireAction$ = command(
  async (
    { set },
    owner: { readonly orgId: string; readonly userId: string },
    state: DesktopShellAuthorization,
    action: "deny" | "revoke",
    signal: AbortSignal,
  ) => {
    const expected = action === "deny" ? "pending" : "approved";
    const terminal = action === "deny" ? "denied" : "revoked";
    if (
      state.status !== expected &&
      state.status !== terminal &&
      state.status !== "expired"
    ) {
      return error(
        409,
        "CONFLICT",
        "This Shell authorization cannot perform that action",
      );
    }
    const applied = await set(
      retireDesktopShellAuthorization$,
      owner,
      state.id,
      action,
      signal,
    );
    if (!applied && state.status === expected) {
      const latest = await set(
        readDesktopShellAuthorization$,
        owner,
        state.id,
        signal,
      );
      if (
        latest?.authorization.status !== terminal &&
        latest?.authorization.status !== "expired"
      ) {
        return error(
          409,
          "CONFLICT",
          "Shell authorization changed; refresh before retrying",
        );
      }
    }
    return undefined;
  },
);

function actionHandler(action: "approve" | "deny" | "revoke") {
  const body$ = bodyResultOf(contract[action]);
  return command(async ({ get, set }, signal: AbortSignal) => {
    const mode = await get(shellAuthorizationMode$);
    signal.throwIfAborted();
    if (mode !== "legacy") {
      return mode === "disabled" ? disabled : unavailable;
    }
    const body = await get(body$);
    signal.throwIfAborted();
    if (!body.ok) {
      return body.response;
    }
    const auth = get(organizationAuthContext$);
    const id = get(params$).id;
    const current = await set(readDesktopShellAuthorization$, auth, id, signal);
    if (!current) {
      return unavailable;
    }
    const state = current.authorization;
    if (action === "approve" && state.status !== "approved") {
      if (state.status === "expired") {
        return error(410, "GONE", "Shell authorization request expired");
      }
      if (state.status !== "pending" || state.approvalBlockedReason !== null) {
        return error(
          409,
          "CONFLICT",
          "Wait for this chat's Run to end and keep the requested computer selected before approving",
        );
      }
      const applied = await set(
        approveDesktopShellAuthorization$,
        auth,
        current,
        signal,
      );
      if (applied.status !== "approved") {
        return error(
          409,
          "CONFLICT",
          "Shell authorization changed; refresh before retrying",
        );
      }
    } else if (action !== "approve") {
      const failure = await set(retireAction$, auth, state, action, signal);
      if (failure) {
        return failure;
      }
    }
    await publishUserSignal([auth.userId], "desktopShellAuthorizationChanged");
    signal.throwIfAborted();
    const result = await set(readDesktopShellAuthorization$, auth, id, signal);
    return result
      ? { status: 200 as const, body: result.authorization }
      : unavailable;
  });
}

const human = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
  accept: ["session"],
} as const;
export const desktopShellAuthorizationRoutes: readonly RouteEntry[] = [
  {
    route: contract.create,
    handler: authRoute(
      {
        requireOrganization: true,
        missingOrganizationStatus: 401,
        accept: ["agent"],
        requiredCapability: "computer-use:shell:write",
      },
      create$,
    ),
  },
  { route: contract.get, handler: authRoute(human, read$) },
  {
    route: contract.approve,
    handler: authRoute(human, actionHandler("approve")),
  },
  { route: contract.deny, handler: authRoute(human, actionHandler("deny")) },
  {
    route: contract.revoke,
    handler: authRoute(human, actionHandler("revoke")),
  },
];
