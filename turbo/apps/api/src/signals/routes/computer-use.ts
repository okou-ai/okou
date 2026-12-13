import { command } from "ccstate";
import { computerUseHostsContract } from "@okouai/api-contracts/contracts/computer-use";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { listComputerUseHosts$ } from "../services/computer-use.service";
import { computerUseSessionHostRoutes } from "./computer-use-session-hosts";
import type { RouteEntry } from "../route-entry";
import { remoteDeviceMode$ } from "../services/remote-device-access";

const computerUseHostNotAuthorized = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      message: "Computer-use host is not authorized for this run",
      code: "FORBIDDEN",
    }),
  }),
});

const hostsListInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const deviceMode =
    auth.tokenType === "agent" && (await set(remoteDeviceMode$, auth, signal));
  const boundHostId =
    auth.tokenType === "agent" && !deviceMode
      ? (auth.computerUseHostId ?? null)
      : undefined;
  if (boundHostId === null) {
    return computerUseHostNotAuthorized;
  }
  const listed = await set(
    listComputerUseHosts$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      ...(deviceMode ? { deviceRunId: auth.runId } : {}),
    },
    signal,
  );
  signal.throwIfAborted();
  const body =
    boundHostId === undefined
      ? listed
      : {
          hosts: listed.hosts.filter((host) => {
            return host.id === boundHostId;
          }),
        };
  return { status: 200 as const, body };
});

/**
 * Resolves the host an agent token may target: the run-bound host, or the
 * requested host in Remote Device mode.
 */
export const commandTarget$ = command(
  async (
    { get, set },
    requestedHostId: string | undefined,
    signal: AbortSignal,
  ) => {
    const auth = get(organizationAuthContext$);
    if (auth.tokenType !== "agent") {
      return {};
    }
    const deviceMode = await set(remoteDeviceMode$, auth, signal);
    const hostId = requestedHostId?.toLowerCase();
    const targetHostId = deviceMode
      ? (hostId ?? auth.computerUseHostId)
      : auth.computerUseHostId;
    return {
      runId: auth.runId,
      deviceMode,
      targetHostId:
        hostId === undefined || hostId === targetHostId
          ? targetHostId
          : undefined,
    };
  },
);

const computerUseAuthOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

const computerUseHostListAuthOptions = {
  ...computerUseAuthOptions,
  requiredCapability: "computer-use:write",
} as const;

export const computerUseRoutes: readonly RouteEntry[] = [
  ...computerUseSessionHostRoutes,
  {
    route: computerUseHostsContract.list,
    handler: authRoute(computerUseHostListAuthOptions, hostsListInner$),
  },
];
