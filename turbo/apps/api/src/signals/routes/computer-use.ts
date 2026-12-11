import { desktopShellContract } from "@okouai/api-contracts/contracts/desktop-shell";
import { command, computed } from "ccstate";
import {
  computerUseAuditEventsContract,
  computerUseCommandContract,
  computerUseHostsContract,
  computerUseWriteCommandContract,
} from "@okouai/api-contracts/contracts/computer-use";

import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf, queryOf } from "../context/request";
import { setResHeader$ } from "../context/hono";
import { waitUntil } from "../context/wait-until";
import {
  createComputerUseCommand$,
  notifyQueuedComputerUseCommand$,
  getComputerUseCommand$,
  getComputerUseCommandScreenshotUrl$,
  computerUseAuditEvents,
  listComputerUseHosts$,
  resolvePipeGrantAccess$,
  resolveRunThreadContext$,
} from "../services/computer-use.service";
import { computerUseSessionHostRoutes } from "./computer-use-session-hosts";
import {
  createComputerUseResultSubscription,
  publishComputerUsePipeWake,
} from "../external/realtime";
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

function notFound(message: string) {
  return {
    status: 404 as const,
    body: { error: { message, code: "NOT_FOUND" } },
  };
}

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

const commandTarget$ = command(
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

const commandCreateBody$ = bodyResultOf(computerUseCommandContract.create);
const commandCreateInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(commandCreateBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const target = await set(commandTarget$, bodyResult.data.hostId, signal);
    if (
      (auth.tokenType === "agent" || bodyResult.data.hostId !== undefined) &&
      !target.targetHostId
    ) {
      return computerUseHostNotAuthorized;
    }

    const result = await set(
      createComputerUseCommand$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        kind: bodyResult.data.kind,
        payload: bodyResult.data,
        timeoutMs: bodyResult.data.timeoutMs,
        ...target,
      },
      signal,
    );
    signal.throwIfAborted();

    if (result.status === "no_host") {
      return notFound("No linked computer-use host found");
    }
    if (result.status === "device_access_required") {
      return computerUseHostNotAuthorized;
    }
    if (result.status === "host_ambiguous") {
      return conflict("Multiple active computer-use hosts are online");
    }
    if (result.status === "host_offline") {
      return conflict("No online computer-use host found");
    }
    if (result.status === "host_unsupported") {
      return conflict("No online computer-use host supports this command");
    }

    if (result.status === "shell_authorization_required") {
      return shellAuthorizationRequired;
    }
    waitUntil(
      set(
        notifyQueuedComputerUseCommand$,
        result.commandId,
        result.notifyHosts,
        signal,
      ),
    );
    const realtime = bodyResult.data.realtime
      ? await createComputerUseResultSubscription(
          {
            userId: auth.userId,
            orgId: auth.orgId,
            commandId: result.commandId,
            timeoutMs: bodyResult.data.timeoutMs,
          },
          signal,
        )
      : undefined;
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        commandId: result.commandId,
        status: result.commandStatus,
        ...(realtime ? { realtime } : {}),
      },
    };
  },
);

const writeCommandCreateBody$ = bodyResultOf(
  computerUseWriteCommandContract.create,
);
const writeCommandCreateInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const bodyResult = await get(writeCommandCreateBody$);
    signal.throwIfAborted();
    if (!bodyResult.ok) {
      return bodyResult.response;
    }

    const target = await set(commandTarget$, bodyResult.data.hostId, signal);
    if (
      (auth.tokenType === "agent" || bodyResult.data.hostId !== undefined) &&
      !target.targetHostId
    ) {
      return computerUseHostNotAuthorized;
    }

    const result = await set(
      createComputerUseCommand$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        kind: bodyResult.data.kind,
        payload: bodyResult.data,
        timeoutMs: bodyResult.data.timeoutMs,
        ...target,
      },
      signal,
    );
    signal.throwIfAborted();

    if (result.status === "no_host") {
      return notFound("No linked computer-use host found");
    }
    if (result.status === "device_access_required") {
      return computerUseHostNotAuthorized;
    }
    if (result.status === "host_ambiguous") {
      return conflict("Multiple active computer-use hosts are online");
    }
    if (result.status === "host_offline") {
      return conflict("No online computer-use host found");
    }
    if (result.status === "host_unsupported") {
      return conflict("No online computer-use host supports this command");
    }

    if (result.status === "shell_authorization_required") {
      return shellAuthorizationRequired;
    }
    waitUntil(
      set(
        notifyQueuedComputerUseCommand$,
        result.commandId,
        result.notifyHosts,
        signal,
      ),
    );
    const realtime = bodyResult.data.realtime
      ? await createComputerUseResultSubscription(
          {
            userId: auth.userId,
            orgId: auth.orgId,
            commandId: result.commandId,
            timeoutMs: bodyResult.data.timeoutMs,
          },
          signal,
        )
      : undefined;
    signal.throwIfAborted();
    return {
      status: 200 as const,
      body: {
        commandId: result.commandId,
        status: result.commandStatus,
        ...(realtime ? { realtime } : {}),
      },
    };
  },
);

const shellAuthorizationRequired = Object.freeze({
  status: 403 as const,
  body: Object.freeze({
    error: Object.freeze({
      code: "SHELL_AUTHORIZATION_REQUIRED",
      message:
        "Shell access requires one-hour approval in this chat. Run okou computer-use shell request-access --reason '<purpose>'. Share the authorization link and end this Run.",
    }),
  }),
});

const shellCreateBody$ = bodyResultOf(desktopShellContract.create);
const shellCreateInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const parsed = await get(shellCreateBody$);
  signal.throwIfAborted();
  if (!parsed.ok) {
    return parsed.response;
  }
  if (auth.tokenType !== "agent") {
    return {
      status: 403 as const,
      body: {
        error: {
          code: "SHELL_CONTEXT_UNSUPPORTED",
          message: "Shell dispatch requires an authorized chat Run.",
        },
      },
    };
  }
  const target = await set(commandTarget$, parsed.data.hostId, signal);
  if (!target.targetHostId) {
    return computerUseHostNotAuthorized;
  }
  const body = parsed.data;
  // The command queue owns only this bounded observation, never the PTY lifetime.
  const timeoutMs = body.waitMs + 15_000;
  const result = await set(
    createComputerUseCommand$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      kind: body.kind,
      payload: body,
      timeoutMs,
      ...target,
    },
    signal,
  );
  signal.throwIfAborted();
  if (result.status === "no_host") {
    return notFound(
      target.deviceMode
        ? "No accessible Desktop connection found. Check okou remote list --json and request device access if needed with okou remote request-access <device-id> --reason <purpose>."
        : "No linked computer-use host found",
    );
  }
  if (result.status === "device_access_required") {
    return computerUseHostNotAuthorized;
  }
  if (result.status === "host_ambiguous") {
    return conflict(
      "Multiple computers are online; authorize the intended computer for this run",
    );
  }
  if (result.status === "host_offline") {
    return conflict("The authorized computer is offline");
  }
  if (result.status === "host_unsupported") {
    return conflict("Update Okou Desktop on this computer to use Shell");
  }
  if (result.status === "shell_authorization_required") {
    return shellAuthorizationRequired;
  }
  waitUntil(
    set(
      notifyQueuedComputerUseCommand$,
      result.commandId,
      result.notifyHosts,
      signal,
    ),
  );
  const realtime = body.realtime
    ? await createComputerUseResultSubscription(
        {
          userId: auth.userId,
          orgId: auth.orgId,
          commandId: result.commandId,
          timeoutMs,
        },
        signal,
      )
    : undefined;
  signal.throwIfAborted();
  return {
    status: 200 as const,
    body: {
      commandId: result.commandId,
      status: result.commandStatus,
      ...(realtime ? { realtime } : {}),
    },
  };
});

const commandGetParams$ = pathParamsOf(computerUseCommandContract.get);
const commandGetInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const params = get(commandGetParams$);
  const target = await set(commandTarget$, undefined, signal);
  if (
    auth.tokenType === "agent" &&
    !target.deviceMode &&
    !target.targetHostId
  ) {
    return computerUseHostNotAuthorized;
  }
  const result = await set(
    getComputerUseCommand$,
    {
      orgId: auth.orgId,
      userId: auth.userId,
      commandId: params.commandId,
      ...(target.deviceMode
        ? { deviceRunId: target.runId }
        : { hostId: target.targetHostId }),
    },
    signal,
  );
  signal.throwIfAborted();

  if (!result) {
    return notFound("Computer-use command not found");
  }
  return { status: 200 as const, body: result };
});

const screenshotUrlParams$ = pathParamsOf(
  computerUseCommandContract.screenshotUrl,
);
const screenshotUrlInner$ = command(
  async ({ get, set }, signal: AbortSignal) => {
    const auth = get(organizationAuthContext$);
    const params = get(screenshotUrlParams$);
    const target = await set(commandTarget$, undefined, signal);
    if (
      auth.tokenType === "agent" &&
      !target.deviceMode &&
      !target.targetHostId
    ) {
      return computerUseHostNotAuthorized;
    }
    const screenshot = await set(
      getComputerUseCommandScreenshotUrl$,
      {
        orgId: auth.orgId,
        userId: auth.userId,
        commandId: params.commandId,
        ...(target.deviceMode
          ? { deviceRunId: target.runId }
          : { hostId: target.targetHostId }),
      },
      signal,
    );
    signal.throwIfAborted();
    if (!screenshot) {
      return notFound("Computer-use command screenshot not found");
    }
    set(setResHeader$, "Cache-Control", "private, no-store");
    return { status: 200 as const, body: screenshot };
  },
);

const auditEventsQuery$ = queryOf(computerUseAuditEventsContract.list);
const auditEventsScope$ = computed((get) => {
  const auth = get(organizationAuthContext$);
  const query = get(auditEventsQuery$);
  return {
    orgId: auth.orgId,
    userId: auth.userId,
    limit: query.limit,
    ...(query.commandId ? { commandId: query.commandId } : {}),
    ...(query.hostId ? { hostId: query.hostId } : {}),
    ...(query.runId ? { runId: query.runId } : {}),
  };
});
const auditEvents$ = computerUseAuditEvents(auditEventsScope$);
const auditEventsListInner$ = command(async ({ get }, signal: AbortSignal) => {
  const body = await get(auditEvents$);
  signal.throwIfAborted();
  return { status: 200 as const, body };
});

const computerUseAuthOptions = {
  requireOrganization: true,
  missingOrganizationStatus: 401,
} as const;

const computerUseCommandAuthOptions = {
  ...computerUseAuthOptions,
  requiredCapability: "computer-use:write",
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
  const directWake =
    parsed.data.mode !== undefined && access.supportsDirectPipe;
  if (directWake && parsed.data.mode !== undefined) {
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
      wakeMode: directWake ? ("direct" as const) : ("legacy" as const),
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
  if (!access.supportsDirectPipe) {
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
    route: desktopShellContract.create,
    handler: authRoute(
      {
        ...computerUseAuthOptions,
        requiredCapability: "computer-use:shell:write",
      },
      shellCreateInner$,
    ),
  },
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
  {
    route: computerUseCommandContract.create,
    handler: authRoute(computerUseCommandAuthOptions, commandCreateInner$),
  },
  {
    route: computerUseWriteCommandContract.create,
    handler: authRoute(computerUseCommandAuthOptions, writeCommandCreateInner$),
  },
  {
    route: computerUseCommandContract.get,
    handler: authRoute(computerUseCommandAuthOptions, commandGetInner$),
  },
  {
    route: computerUseCommandContract.screenshotUrl,
    handler: authRoute(computerUseCommandAuthOptions, screenshotUrlInner$),
  },
  {
    route: computerUseAuditEventsContract.list,
    handler: authRoute(computerUseAuthOptions, auditEventsListInner$),
  },
];
