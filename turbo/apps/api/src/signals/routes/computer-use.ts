import { command, computed } from "ccstate";
import { computerUseHostsContract } from "@okouai/api-contracts/contracts/computer-use";

import { notFound } from "../../lib/error";
import { remoteIdentity$, agentCredential$ } from "../auth/remote";
import { authRoute } from "../auth/auth-route";
import { pathParamsOf } from "../context/request";
import {
  listComputerUseHosts$,
  readComputerUseHost$,
} from "../services/computer-use.service";
import { computerUseSessionHostRoutes } from "./computer-use-session-hosts";
import type { RouteEntry } from "../route-entry";

const hostOwner$ = computed((get) => {
  const auth = get(remoteIdentity$);
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    credentialActive: get(agentCredential$)?.active,
  };
});

const hostsListInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const body = await set(listComputerUseHosts$, get(hostOwner$), signal);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

const hostReadInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const { hostId: connectionId } = get(
    pathParamsOf(computerUseHostsContract.get),
  );
  const host = await set(
    readComputerUseHost$,
    { ...get(hostOwner$), connectionId },
    signal,
  );
  signal.throwIfAborted();
  return host
    ? { status: 200 as const, body: host }
    : notFound("Computer-use host not found");
});

const computerUseAuthOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

const computerUseHostListAuthOptions = {
  ...computerUseAuthOptions,
  agentAccess: "computer-use:write",
  remoteAgent: true,
} as const;

export const computerUseRoutes: readonly RouteEntry[] = [
  ...computerUseSessionHostRoutes,
  {
    route: computerUseHostsContract.list,
    handler: authRoute(computerUseHostListAuthOptions, hostsListInner$),
  },
  {
    route: computerUseHostsContract.get,
    handler: authRoute(computerUseHostListAuthOptions, hostReadInner$),
  },
];
