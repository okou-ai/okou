import { desktopShellContract } from "@okouai/api-contracts/contracts/desktop-shell";
import { command } from "ccstate";
import { computerUseHostsContract } from "@okouai/api-contracts/contracts/computer-use";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import {
  listComputerUseHosts$,
  PIPE_DIRECT_CAPABILITY,
  resolvePipeGrantAccess$,
  resolveRunThreadContext$,
} from "../services/computer-use.service";
import { computerUseSessionHostRoutes } from "./computer-use-session-hosts";
import { publishComputerUsePipeWake } from "../external/realtime";
import type { RouteEntry } from "../route-entry";
import {
  createPipeGrant,
  pipeRelayUrl,
  signPipeHostGrant,
  verifyPipeClientSignature,
} from "../services/pipe-grant";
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

function conflict(message: string) {
  return {
    status: 409 as const,
    body: { error: { message, code: "CONFLICT" } },
  };
}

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

const pipeCreateBody$ = bodyResultOf(desktopShellContract.createPipe);
const pipeCreateInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const parsed = await get(pipeCreateBody$);
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    return computerUseHostNotAuthorized;
  }
  const target = await set(commandTarget$, parsed.data.hostId, signal);
  if (!target.targetHostId || !target.runId) {
    return computerUseHostNotAuthorized;
  }
  const access = await set(
    resolvePipeGrantAccess$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      runId: target.runId,
      deviceMode: target.deviceMode ?? false,
      targetHostId: target.targetHostId,
      requiredCapability: PIPE_DIRECT_CAPABILITY,
    },
    signal,
  );
  signal.throwIfAborted();
  if (access.status === "not_authorized") {
    return computerUseHostNotAuthorized;
  }
  if (access.status === "host_offline") {
    return conflict("The authorized computer is offline");
  }
  if (access.status === "host_unsupported") {
    return conflict(
      "The authorized computer does not support direct pipe wake",
    );
  }
  const thread = await set(
    resolveRunThreadContext$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      runId: target.runId,
    },
    signal,
  );
  signal.throwIfAborted();
  const grant = createPipeGrant({
    orgId: auth.orgId,
    userId: auth.userId,
    port: parsed.data.port,
    maxTtlSeconds: access.maxTtlSeconds,
  });
  const relayUrl = pipeRelayUrl();
  if (parsed.data.mode !== undefined) {
    await publishComputerUsePipeWake(
      {
        userId: auth.userId,
        orgId: auth.orgId,
        hostId: access.hostId,
        connectionGeneration: access.connectionGeneration,
      },
      {
        pipeId: grant.pipeId,
        sub: grant.sub,
        port: grant.port,
        exp: grant.exp,
        hostSig: grant.hostSig,
        mode: parsed.data.mode,
        relayUrl,
      },
    );
    signal.throwIfAborted();
  }
  set(setResHeader$, "Cache-Control", "private, no-store");
  return {
    status: 200 as const,
    body: {
      ...grant,
      wakeMode: "direct" as const,
      relayUrl,
      ...(thread ? { threadId: thread.threadId } : {}),
      ...(thread?.threadTitle ? { threadTitle: thread.threadTitle } : {}),
    },
  };
});

const pipeWakeBody$ = bodyResultOf(desktopShellContract.wakePipe);
const pipeWakeInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const parsed = await get(pipeWakeBody$);
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  const auth = get(organizationAuthContext$);
  if (auth.tokenType !== "agent") {
    return computerUseHostNotAuthorized;
  }
  const target = await set(commandTarget$, parsed.data.hostId, signal);
  if (!target.targetHostId || !target.runId) {
    return computerUseHostNotAuthorized;
  }
  const access = await set(
    resolvePipeGrantAccess$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      runId: target.runId,
      deviceMode: target.deviceMode ?? false,
      targetHostId: target.targetHostId,
      requiredCapability: PIPE_DIRECT_CAPABILITY,
    },
    signal,
  );
  signal.throwIfAborted();
  if (access.status === "not_authorized") {
    return computerUseHostNotAuthorized;
  }
  if (access.status === "host_offline") {
    return conflict("The authorized computer is offline");
  }
  if (access.status === "host_unsupported") {
    return conflict(
      "The authorized computer does not support direct pipe wake",
    );
  }
  if (
    !verifyPipeClientSignature({
      pipeId: parsed.data.pipeId,
      orgId: auth.orgId,
      userId: auth.userId,
      port: parsed.data.port,
      exp: parsed.data.exp,
      clientSig: parsed.data.clientSig,
    })
  ) {
    return computerUseHostNotAuthorized;
  }
  const hostSig = signPipeHostGrant({
    pipeId: parsed.data.pipeId,
    orgId: auth.orgId,
    userId: auth.userId,
    port: parsed.data.port,
    exp: parsed.data.exp,
  });
  await publishComputerUsePipeWake(
    {
      userId: auth.userId,
      orgId: auth.orgId,
      hostId: access.hostId,
      connectionGeneration: access.connectionGeneration,
    },
    {
      pipeId: parsed.data.pipeId,
      sub: `${auth.orgId}:${auth.userId}`,
      port: parsed.data.port,
      exp: parsed.data.exp,
      hostSig,
      mode: parsed.data.mode,
      relayUrl: pipeRelayUrl(),
    },
  );
  signal.throwIfAborted();
  set(setResHeader$, "Cache-Control", "private, no-store");
  return { status: 200 as const, body: { ok: true as const } };
});

export const computerUseRoutes: readonly RouteEntry[] = [
  ...computerUseSessionHostRoutes,
  {
    route: desktopShellContract.createPipe,
    handler: authRoute(
      {
        ...computerUseAuthOptions,
        accept: ["agent"],
        requiredCapability: "computer-use:shell:write",
      },
      pipeCreateInner$,
    ),
  },
  {
    route: desktopShellContract.wakePipe,
    handler: authRoute(
      {
        ...computerUseAuthOptions,
        accept: ["agent"],
        requiredCapability: "computer-use:shell:write",
      },
      pipeWakeInner$,
    ),
  },
  {
    route: computerUseHostsContract.list,
    handler: authRoute(computerUseHostListAuthOptions, hostsListInner$),
  },
];
