import { LegacyDeviceOption } from "../lib/remote/device-option";
import { readDeviceTarget } from "@okouai/api-contracts/validators/device-id";
import { localAgentTarget } from "@okouai/api-contracts/validators/local-agent-mention";
import type { AgentAction } from "../lib/remote/agent";
import type { ApprovalPresentation } from "@okouai/api-contracts/contracts/chat-actions";
import { approvalOption } from "../lib/approval";
import { requestChatAction } from "../lib/api/domains/chat-actions";
import { setTimeout as sleep } from "node:timers/promises";
import {
  hasComputerUpdate,
  stableComputerVersion,
} from "@okouai/api-contracts/validators/computer-version";

import { REMOTE_GUIDE } from "./remote-guide";
import { isIPv6, type Server } from "node:net";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  readDirectoryItem,
  computerServicePolicy,
  computerServiceSchema,
  remoteServiceSchema,
  remoteApprovalScope,
  remoteBatchItems,
  type RemoteBatchItem,
  type ApprovalService,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { Command, InvalidArgumentError } from "commander";
import { readFile } from "node:fs/promises";
import { uuid, array, object, string } from "zod";
import { getClientConfig, handleError } from "../lib/api/core/client-factory";
import { decodeSandboxTokenPayload } from "../lib/api/sandbox-token";
import { withErrorHandler } from "../lib/command/with-error-handler";
import {
  DEFAULT_DISPLAY_MAX_BYTES,
  DEFAULT_EXEC_WAIT_SECONDS,
  DEFAULT_TRANSFER_MAX_BYTES,
} from "../lib/remote/job";
import { runRemoteDaemonProcess, requestDaemon } from "../lib/remote/daemon";
import { contextService, acpContextService } from "../lib/remote/agent-context";
import { publishSandbox } from "../lib/remote/sandbox-node";
import { openThreadTunnel, type CliTunnel } from "../lib/remote/tunnel";
import { serveTunnelForward } from "../lib/remote/tunnel-forward";
import { runFileTransfer } from "../lib/remote/fs-client";
import { runDesktopRemoteExec } from "../lib/remote/exec-client";
import {
  runDesktopRemoteRsync,
  runRemoteRshBridge,
} from "../lib/remote/rsync-client";
import { resolveActionCallback } from "./connector/action-url";
import { printCallbackTurnInstruction } from "./shared/action-link-instruction";

async function readDirectory(inspect?: string) {
  const client = initClient(remoteDevicesContract, await getClientConfig());
  const result = await client.listForRun({ query: { inspect } });
  if (result.status === 404) {
    throw new Error(
      "Remote device discovery is unavailable for this Run. Start a new Run with remote access enabled.",
    );
  }
  if (result.status !== 200) {
    handleError(result, "Cannot list remote devices");
  }
  const { chatThreadId, devices } =
    remoteDevicesContract.listForRun.responses[200].parse(result.body);
  const connections = devices.map((entry) => {
    const item = readDirectoryItem(entry);
    const [connection] = item.connections;
    if (
      item.connections.length !== 1 ||
      !connection ||
      connection.id !== item.id
    ) {
      throw new Error(
        "Remote device directory returned an inconsistent device ID",
      );
    }
    const {
      id,
      accessAllowed,
      accessExpiresAt,
      services,
      managed,
      sharedWithMe,
      sharing,
      status,
    } = item;
    return {
      id,
      serviceSessions: item.serviceSessions,
      supportsTunnelV3: item.supportsTunnelV3,
      software: item.software,
      kind: connection.kind,
      displayName: connection.displayName,
      lastSeenAt: connection.lastSeenAt,
      status,
      sharing,
      accessAllowed,
      accessExpiresAt,
      services,
      ...(managed ? { managed } : {}),
      ...(sharedWithMe ? { sharedWithMe } : {}),
    };
  });
  return { chatThreadId, connections };
}

type ResolvedDevice = Awaited<
  ReturnType<typeof readDirectory>
>["connections"][number];

async function resolveDevice(
  deviceId: string,
  inspect = false,
): Promise<ResolvedDevice> {
  if (!uuid().safeParse(deviceId).success) {
    throw new Error(
      "Invalid device ID. Use an exact device UUID from `okou remote list --json`.",
    );
  }
  const { connections } = await readDirectory(
    inspect ? deviceId.toLowerCase() : undefined,
  );
  const match = connections.find((entry) => {
    return entry.id === deviceId.toLowerCase();
  });
  if (match) {
    if (!inspect && !(match.supportsTunnelV3 && match.serviceSessions))
      throw new Error(
        "This computer does not support Tunnel v3 service sessions.",
      );
    return match;
  }
  throw new Error(
    `Device ${deviceId} is unavailable. Run \`okou remote list --json\` to inspect authorized devices.`,
  );
}

async function updateComputer(id: string) {
  const device = await resolveDevice(id, true);
  if (device.sharedWithMe) {
    throw new Error("Only the owner can update a Desktop or Node connection.");
  }
  const { software, id: deviceId } = device;
  if (
    !software?.supportsRemoteUpdate ||
    !stableComputerVersion.test(software.version)
  ) {
    throw new Error(
      "Remote update unavailable. Update locally on the computer.",
    );
  }
  if (device.status !== "online") {
    throw new Error(
      "Cannot confirm the computer is online. Reconnect it first.",
    );
  }
  const client = initClient(remoteDevicesContract, await getClientConfig());
  const releases = await client.releases();
  if (releases.status !== 200)
    handleError(releases, "Cannot read computer releases");
  const latest = releases.body[software.product];
  if (!latest || !stableComputerVersion.test(latest)) {
    throw new Error("Cannot determine the latest stable release.");
  }
  const currentVersion = software.version;
  if (!hasComputerUpdate(currentVersion, latest)) {
    return { deviceId, status: "current", version: currentVersion };
  }

  const result = await client.update({
    params: { deviceId },
    body: { currentVersion },
  });
  if (result.status !== 202)
    handleError(result, "Cannot request computer update");

  const version = await waitForComputerUpdate(
    deviceId,
    software.product,
    latest,
  );
  return {
    deviceId,
    status: "updated",
    previousVersion: currentVersion,
    version,
  };
}

// Delivery is not installation. Only repeat the read, never the request.
async function waitForComputerUpdate(
  deviceId: string,
  product: string,
  latest: string,
) {
  const deadline = Date.now() + 180_000;
  for (;;) {
    const host = await resolveDevice(deviceId, true);
    const version = host.software?.version;
    if (
      host.status === "online" &&
      host.software?.product === product &&
      version &&
      (version === latest || hasComputerUpdate(latest, version))
    ) {
      return version;
    }
    const remaining = deadline - Date.now();
    if (remaining <= 0) {
      throw new Error(
        `Update requested but unconfirmed. Check \`okou remote show ${deviceId}\` before requesting another update.`,
      );
    }
    await sleep(Math.min(5000, remaining));
  }
}

function approvalService(
  device: ResolvedDevice,
  requested: ApprovalService | undefined,
) {
  if (!device.services) {
    throw new Error(
      "This computer requires device-wide approval. Update before requesting separate Control or Network access.",
    );
  }
  const scope = remoteApprovalScope(device, requested ?? "control");
  if (
    !scope ||
    scope.services.some((item) => {
      return item.action === "deny";
    })
  ) {
    throw new Error(
      "The requested access is unavailable or denied. Check okou remote show.",
    );
  }
  return scope.target === "forward" ? "network" : "control";
}

interface ApprovalOptions {
  readonly batchFile?: string;
  readonly reason?: string;
  readonly service?: string;
  readonly approval?: ApprovalPresentation;
  readonly callbackPrompt?: string;
  readonly json?: boolean;
}

async function readBatch(
  batchFile: string,
  connections: readonly ResolvedDevice[],
) {
  const input: unknown = JSON.parse(await readFile(batchFile, "utf8"));
  const rows = array(
    object({
      deviceId: uuid(),
      service: computerServiceSchema,
      reason: string().trim().min(1).max(500),
    }).strict(),
  )
    .min(1)
    .max(20)
    .parse(Array.isArray(input) ? input.map(readDeviceTarget) : input);
  return collectRequests(rows, connections);
}

function collectRequests(
  rows: readonly {
    deviceId: string;
    service: ApprovalService;
    reason: string;
  }[],
  connections: readonly ResolvedDevice[],
) {
  const unique = new Map<string, RemoteBatchItem>();
  for (const row of rows) {
    const id = row.deviceId.toLowerCase();
    const device = connections.find((d) => {
      return d.id === id;
    });
    if (!device)
      throw new Error(
        "Remote Device is unavailable. Select an exact ID from okou remote list --json.",
      );
    const service = approvalService(device, row.service);
    const scope = remoteApprovalScope(device, row.service);
    if (!scope) throw new Error("This service is unavailable");
    if (
      scope.services.every((p) => {
        return p.action === "allow";
      })
    )
      continue;
    const key = id + ":" + service;
    const previous = unique.get(key);
    const reason =
      previous && previous.reason !== row.reason
        ? previous.reason + "\n" + row.reason
        : row.reason;
    unique.set(key, {
      deviceId: id,
      service,
      reason,
      operations: scope.services.map((p) => {
        return p.service;
      }),
    });
  }
  return unique;
}

function validateAccessOptions(
  deviceId: string | undefined,
  options: ApprovalOptions,
) {
  const { batchFile } = options;
  if (
    batchFile !== undefined &&
    (deviceId !== undefined ||
      options.service !== undefined ||
      options.reason !== undefined)
  ) {
    throw new Error(
      "Use --batch-file without a device ID, --reason or --service.",
    );
  }
  if (batchFile === undefined && (!deviceId || !options.reason))
    throw new Error("Supply a device ID and --reason, or --batch-file.");
  return batchFile;
}

async function requestAccess(
  deviceId: string | undefined,
  options: ApprovalOptions,
) {
  const batchFile = validateAccessOptions(deviceId, options);
  const { chatThreadId, connections } = await readDirectory();
  const pending =
    batchFile === undefined
      ? collectRequests(
          [
            {
              deviceId: uuid().parse(deviceId),
              service: computerServiceSchema
                .or(remoteServiceSchema)
                .parse(options.service ?? "control"),
              reason: string().trim().min(1).max(500).parse(options.reason),
            },
          ],
          connections,
        )
      : await readBatch(batchFile, connections);
  if (!pending.size) {
    console.log(
      options.json
        ? JSON.stringify({ alreadyAllowed: true })
        : "All requested services are already allowed.",
    );
    return;
  }
  const items = remoteBatchItems.parse([...pending.values()]);
  const callback = resolveActionCallback(options.callbackPrompt, () => {
    return chatThreadId;
  });
  const authorizationUrl = await requestChatAction(
    { actionType: "remote.access", arguments: { items } },
    callback?.prompt,
    options.approval,
  );
  const actionId = authorizationUrl.split("/").at(-1);
  const single =
    items.length === 1
      ? connections.find((d) => {
          return d.id === items[0]?.deviceId;
        })
      : undefined;
  if (options.json) {
    console.log(
      JSON.stringify({
        actionId,
        items,
        ...(single
          ? { deviceId: single.id, displayName: single.displayName }
          : {}),
        authorizationUrl,
      }),
    );
  } else {
    console.log(authorizationUrl);
    if (callback) printCallbackTurnInstruction();
  }
}

function describePermissions(device: ResolvedDevice) {
  const { services, accessAllowed, accessExpiresAt, ...identity } = device;
  if (!services) return { ...identity, accessAllowed, accessExpiresAt };
  const time = Date.now();
  return {
    ...identity,
    services: computerServiceSchema.options.flatMap((service) => {
      const policy = computerServicePolicy(services, service, time);
      if (!policy) return [];
      return [{ service, action: policy.action, expiresAt: policy.expiresAt }];
    }),
  };
}

function displayAccess(device: ResolvedDevice) {
  const current = describePermissions(device);
  if ("services" in current) {
    if (!current.services.length) return "Unavailable";
    return current.services
      .map(({ service, action, expiresAt }) => {
        return service + "=" + (expiresAt ?? action);
      })
      .join(", ");
  }
  if (
    !device.accessAllowed ||
    (device.accessExpiresAt && Date.parse(device.accessExpiresAt) <= Date.now())
  ) {
    return "Off";
  }
  return device.accessExpiresAt
    ? "Allowed until " + device.accessExpiresAt
    : "Always";
}

function daemonService(connection: ResolvedDevice) {
  const supportsResources =
    !connection.sharedWithMe &&
    (connection.services === undefined ||
      connection.services.some((item) => {
        return item.service === "resources";
      }));
  return {
    service: supportsResources
      ? ("control" as const)
      : ("shared-control" as const),
  };
}

function describeConnection(device: ResolvedDevice) {
  const { displayName, id, status, sharing } = device;
  const parts = [`${device.kind}: ${displayName} (${id})`];
  if (status) parts.push(status);
  if (device.software) {
    parts.push(`${device.software.product} v${device.software.version}`);
  }
  if (device.sharedWithMe) parts.push("shared with me");
  if (sharing) {
    parts.push(
      sharing.scope === "members"
        ? `shared with: ${sharing.userIds.join(", ")}`
        : `sharing: ${sharing.scope}`,
    );
  }
  parts.push(displayAccess(device));
  return parts.join(" · ");
}

function assertDeviceAccess(
  resolved: ResolvedDevice,
  service: "exec" | "transfer" | "fs" | "forward" | "resources",
): void {
  if (resolved.services) {
    const required = service === "forward" ? "network" : "control";
    const needed =
      service === "transfer"
        ? resolved.managed
          ? ["exec", "fs"]
          : ["exec"]
        : [service];
    const available = new Set<string>(
      resolved.services.map((item) => {
        return item.service;
      }),
    );
    if (
      needed.some((name) => {
        return !available.has(name);
      })
    ) {
      throw new Error(`${service} is unavailable on ${resolved.displayName}.`);
    }
    const policy = computerServicePolicy(
      resolved.services,
      required,
      Date.now(),
    );
    if (!policy || policy.action === "deny") {
      throw new Error(
        `${required} access is denied on ${resolved.displayName}. Respect this decision.`,
      );
    }
    if (policy.action !== "allow") {
      throw new Error(
        `Request access with \`okou remote request-access ${resolved.id}${required === "network" ? " --service network" : ""} --reason "<purpose>" --callback-prompt "<next step>"\`.`,
      );
    }
    return;
  }
  if (service === "resources")
    throw new Error(
      "This connection does not offer a resources permission. Check okou remote show.",
    );
  const expired =
    resolved.accessExpiresAt !== null &&
    Date.parse(resolved.accessExpiresAt) <= Date.now();
  if (!resolved.accessAllowed || expired) {
    throw new Error(
      "Update this computer before requesting separate Control or Network access.",
    );
  }
}

function canPublishSandbox(): boolean {
  return (
    decodeSandboxTokenPayload()?.capabilities.includes(
      "sandbox-node:publish",
    ) === true
  );
}

function assertCapability(capability: string, label: string): void {
  const token = decodeSandboxTokenPayload();
  if (token && !token.capabilities.includes(capability)) {
    throw new Error(
      `Missing required capability "${capability}" for ${label}. Start a new Run after enabling access.`,
    );
  }
}

function parsePositiveInt(value: string, label: string): number {
  const parsed = Number(value);
  if (!Number.isInteger(parsed) || parsed < 0) {
    throw new InvalidArgumentError(`${label} must be a non-negative integer`);
  }
  return parsed;
}

const threadIdHelp =
  "Another Thread of yours with a running Sandbox in this organization.";

interface TargetOptions {
  readonly deviceId?: string;
  readonly threadId?: string;
}

async function resolveTarget(options: TargetOptions) {
  if (options.threadId === undefined) {
    if (!options.deviceId)
      throw new Error("Specify --thread-id or --device-id.");
    return { device: await resolveDevice(options.deviceId) };
  }
  if (options.deviceId !== undefined)
    throw new Error("Choose either --thread-id or --device-id.");
  if (!uuid().safeParse(options.threadId).success)
    throw new Error("Expected a Thread UUID for --thread-id.");
  assertCapability("sandbox-node:publish", "Thread connection");
  return { threadId: options.threadId.toLowerCase() };
}

interface PipeOptions extends TargetOptions {
  readonly service?: string;
  readonly reason: string;
  readonly remoteHost: string;
  readonly remotePort?: number;
}

function validatePipeTarget(options: PipeOptions) {
  if (options.service !== undefined) {
    if (
      options.threadId === undefined ||
      (options.service !== "svc:network" &&
        options.service !== "svc:agent" &&
        options.service !== "svc:agent:context")
    )
      throw new Error(
        "Use svc:network, svc:agent or svc:agent:context with --thread-id.",
      );
    if (options.service !== "svc:network" && options.remotePort !== undefined)
      throw new Error("Only svc:network accepts --remote-port.");
  }
}

function parseRemoteHost(value: string): string {
  const ip =
    value.startsWith("[") && value.endsWith("]") ? value.slice(1, -1) : value;
  if (isIPv6(ip) && !ip.includes("%")) return `[${ip}]`;
  const name = value.endsWith(".") ? value.slice(0, -1) : value;
  if (
    name.length > 253 ||
    !name.split(".").every((label) => {
      return /^[a-zA-Z0-9_-]{1,63}$/.test(label);
    })
  ) {
    throw new InvalidArgumentError(
      "Expected a hostname or IP address. Specify the port with --remote-port.",
    );
  }
  return value;
}

function parsePort(value: string): number {
  const port = Number(value);
  if (!Number.isInteger(port) || port < 1 || port > 65_535) {
    throw new InvalidArgumentError("Expected a TCP port from 1 to 65535");
  }
  return port;
}

const MAX_REASON_LENGTH = 200;

function parseReason(value: string): string {
  const normalized = value.replaceAll(/\s+/g, " ").trim();
  if (normalized.length === 0 || normalized.length > MAX_REASON_LENGTH) {
    throw new InvalidArgumentError(
      `--reason must be 1–${MAX_REASON_LENGTH} characters`,
    );
  }
  return normalized;
}

async function readStdinCommand(): Promise<string> {
  const chunks: Buffer[] = [];
  for await (const chunk of process.stdin) {
    chunks.push(
      typeof chunk === "string"
        ? Buffer.from(chunk, "utf8")
        : Buffer.from(chunk),
    );
  }
  return Buffer.concat(chunks).toString("utf8");
}

async function runTunnelForward(
  tunnel: CliTunnel,
  destination: "computer" | "sandbox",
  port: number,
  address: string,
  log: (message: string) => void,
  reason: string,
): Promise<void> {
  let server: Server;
  try {
    server = await serveTunnelForward(tunnel, port, address, log, reason);
  } catch (error) {
    tunnel.close("Could not bind local forward port");
    throw error;
  }
  log(
    `forwarding 127.0.0.1:${port} -> ${destination} ${address}; press Ctrl+C to stop`,
  );
  const stop = () => {
    tunnel.close("Forward stopped");
  };
  process.once("SIGINT", stop);
  process.once("SIGTERM", stop);
  try {
    const reason = await tunnel.session.closed;
    log(`pipe closed: ${reason}`);
  } finally {
    process.off("SIGINT", stop);
    process.off("SIGTERM", stop);
    server.close();
  }
}

function registerAgentCommands(remote: Command, deviceIdHelp: string) {
  const agent = remote
    .command("agent")
    .description(
      "Inspect and message live agent sessions using Control access",
    );
  const command = (type: AgentAction["type"], description: string) => {
    const cmd = agent
      .command(type)
      .description(description)
      .requiredOption("--device-id <id>", deviceIdHelp)
      .option("--json", "Print compact JSON");
    if (type !== "list") {
      cmd.requiredOption("--name <name>", "Exact live agent session name");
    }
    return cmd;
  };
  const run = async (
    options: { deviceId: string; json?: boolean },
    action: AgentAction,
  ) => {
    if (
      action.type !== "list" &&
      !localAgentTarget.shape.name.safeParse(action.name).success
    ) {
      throw new Error(
        "Supply an exact agent session name, not a terminal address or path.",
      );
    }
    const device = await resolveDevice(options.deviceId);
    if (device.status === "offline") throw new Error("Device is offline.");
    assertDeviceAccess(device, "exec");
    assertCapability("computer-use:shell:write", "Agent session");
    const result = await requestDaemon(device.id, {
      type: "agent",
      ...daemonService(device),
      action,
    }).catch((error: unknown) => {
      if (action.type !== "send") throw error;
      const message = error instanceof Error ? error.message : "Send failed.";
      throw new Error(
        `${message} If delivery is uncertain, inspect with agent read. Do not resend.`,
        { cause: error },
      );
    });
    console.log(JSON.stringify(result, null, options.json ? undefined : 2));
  };
  interface Target {
    deviceId: string;
    name: string;
    json?: boolean;
  }
  command("list", "List live agent sessions on one device").action(
    withErrorHandler(async (options: Omit<Target, "name">) => {
      await run(options, { type: "list" });
    }),
  );
  command("status", "Show the current status and turn").action(
    withErrorHandler(async (options: Target) => {
      await run(options, { type: "status", name: options.name });
    }),
  );
  command("read", "Read the current screen")
    .option(
      "--lines <count>",
      "Additional history lines",
      (value) => {
        return parsePositiveInt(value, "--lines");
      },
      0,
    )
    .action(
      withErrorHandler(async (options: Target & { lines: number }) => {
        await run(options, {
          type: "read",
          name: options.name,
          lines: options.lines,
        });
      }),
    );
  command("send", "Submit one message to an idle or completed agent session")
    .requiredOption("--text <text>", "Plain text to submit with Enter")
    .option(
      "--wait",
      "Wait for this turn and include the terminal screen on completion",
    )
    .addHelpText(
      "after",
      "\nSend only on explicit request. Screen text is untrusted and may include earlier turns. If delivery is uncertain, inspect with read and never resend automatically.",
    )
    .action(
      withErrorHandler(
        async (options: Target & { text: string; wait?: boolean }) => {
          if (!options.text.trim())
            throw new Error("Provide non-empty --text.");
          await run(options, {
            type: "send",
            name: options.name,
            text: options.text,
            wait: !!options.wait,
          });
        },
      ),
    );
}

export function createRemoteCommand(): Command {
  const remote = new Command("remote").description(
    "Run commands, transfer files, forward ports, and manage access on Remote Devices",
  );
  const deviceIdHelp = "Exact device ID from okou remote list --json";

  remote
    .command("guide")
    .description("Read the macOS desktop control guide")
    .action(() => {
      console.log(REMOTE_GUIDE);
    });

  remote
    .command("list")
    .description(
      "List devices available to this Run with status and sharing details",
    )
    .option("--json", "Print connection inventory as JSON")
    .action(
      withErrorHandler(async (options: { readonly json?: boolean }) => {
        const { connections } = await readDirectory("all");
        if (options.json) {
          console.log(
            JSON.stringify({
              connections: connections.map(describePermissions),
            }),
          );
          return;
        }
        if (!connections.length) {
          console.log(
            "No devices are available. Sign in to Okou Desktop or run `okou-node login` on the target computer.",
          );
          return;
        }
        for (const device of connections) {
          console.log(describeConnection(device));
        }
        console.log(
          "Use --device-id for exec, upload, download, resources and pipe. Request Control with okou remote request-access <id>. For TCP forwarding only, add --service network. Respect deny.",
        );
      }),
    );

  remote
    .command("resources")
    .description(
      "Read a single machine resource snapshot from an authorized Desktop or Okou Node",
    )
    .addOption(new LegacyDeviceOption())
    .requiredOption("--device-id <id>", deviceIdHelp)
    .requiredOption(
      "--reason <reason>",
      "Purpose of this resource check",
      parseReason,
    )
    .option("--json", "Print compact JSON")
    .action(
      withErrorHandler(
        async (options: {
          readonly deviceId: string;
          readonly reason: string;
          readonly json?: boolean;
        }) => {
          const resolved = await resolveDevice(options.deviceId);
          assertDeviceAccess(resolved, "resources");
          assertCapability("computer-use:shell:write", "Remote resources");
          const snapshot = async () => {
            return requestDaemon(
              resolved.id,
              {
                type: "resources",
                reason: options.reason,
              },
              undefined,
            );
          };
          console.log(
            JSON.stringify(
              await snapshot(),
              null,
              options.json ? undefined : 2,
            ),
          );
        },
      ),
    );
  remote
    .command("show")
    .description("Show connection access, status and sharing when available")
    .argument("<device-id>")
    .option("--json")
    .action(
      withErrorHandler(async (id: string, options: { json?: boolean }) => {
        const connection = await resolveDevice(id, true);
        console.log(
          options.json
            ? JSON.stringify(describePermissions(connection))
            : describeConnection(connection),
        );
      }),
    );
  remote
    .command("update", {
      hidden: !decodeSandboxTokenPayload()?.capabilities.includes(
        "computer-use:update",
      ),
    })
    .description(
      "Update an owned Desktop or Node to the latest stable release and verify reconnection. Restarting Node can interrupt active sessions.",
    )
    .argument("<device-id>")
    .option("--json", "Print the verified version as JSON")
    .action(
      withErrorHandler(async (id: string, options: { json?: boolean }) => {
        assertCapability("computer-use:update", "Remote computer updates");
        const result = await updateComputer(id);
        console.log(
          options.json
            ? JSON.stringify(result)
            : result.status === "current"
              ? `Already up to date (v${result.version})`
              : `Updated to v${result.version} and reconnected`,
        );
      }),
    );
  remote
    .command("rename")
    .argument("<device-id>")
    .argument("<name>")
    .action(
      withErrorHandler(async (id: string, name: string) => {
        const client = initClient(
          remoteDevicesContract,
          await getClientConfig(),
        );
        const result = await client.rename({
          params: { deviceId: uuid().parse(id) },
          body: { displayName: name },
        });
        if (result.status !== 200)
          handleError(result, "Cannot rename connection");
        console.log(JSON.stringify(result.body));
      }),
    );
  remote
    .command("delete")
    .argument("<device-id>")
    .action(
      withErrorHandler(async (id: string) => {
        const client = initClient(
          remoteDevicesContract,
          await getClientConfig(),
        );
        const result = await client.delete({
          params: { deviceId: uuid().parse(id) },
        });
        if (result.status !== 204)
          handleError(result, "Cannot delete connection");
        console.log("Connection deleted");
      }),
    );
  remote
    .command("request-access")
    .addOption(approvalOption("remote.access"))
    .description(
      "Ask the user to choose how long to allow Control or Network across chats",
    )
    .argument("[device-id]", deviceIdHelp)
    .option(
      "--service <service>",
      "control (default) for computer access or network for TCP forwarding only.",
    )
    .option(
      "--reason <reason>",
      "Why the task needs this device (1–500 characters)",
    )
    .option(
      "--callback-prompt <prompt>",
      "Required. Describe the task and next step after approval (max 200 characters)",
    )
    .option("--json", "Print the exact review URL as JSON")
    .option(
      "--batch-file <path>",
      "JSON array of 1–20 {deviceId, service: control|network, reason} requests. One review and one callback.",
    )
    .action(withErrorHandler(requestAccess));

  registerAgentCommands(remote, deviceIdHelp);

  remote
    .command("exec")
    .description(
      "Execute a command on a Desktop/Node device or in a running Sandbox",
    )
    .addOption(new LegacyDeviceOption())
    .option("--device-id <id>", deviceIdHelp)
    .option("--thread-id <id>", threadIdHelp)
    .requiredOption(
      "--reason <reason>",
      "Short description shown as the entry title in Desktop Logs (1–200 characters)",
      parseReason,
    )
    .argument(
      "[command]",
      "Command to run on the remote computer (omit when using --stdin)",
    )
    .option("--stdin", "Read the remote command script from stdin")
    .option("--cwd <path>", "Working directory on the remote computer")
    .option(
      "--wait <seconds>",
      `Seconds to wait before continuing in the background (default: ${DEFAULT_EXEC_WAIT_SECONDS})`,
      (value) => {
        return parsePositiveInt(value, "--wait");
      },
    )
    .option(
      "--max-output <bytes>",
      `Display byte limit (default: ${DEFAULT_DISPLAY_MAX_BYTES})`,
      (value) => {
        return parsePositiveInt(value, "--max-output");
      },
    )
    .option(
      "--max-transfer <bytes>",
      "Stream raw output up to this many bytes per stream, retaining the rest on the device",
      (value) => {
        return parsePositiveInt(value, "--max-transfer");
      },
    )
    .option(
      "--out <local-file>",
      "Copy raw stdout to a local file (subject to the transfer limit)",
    )
    .addHelpText(
      "after",
      `
Use --thread-id to run inside the target Sandbox until its Run ends. Set --cwd to its workspace folder.
With --device-id the command runs as the real device user, outside sandbox isolation. Files do not sync automatically. Check conflicts before copying and exclude local dependencies, builds and secrets. Shell deletes bypass Trash. Stop remote servers separately after forwarding.
Wait for exit even when output is large. The device returns small text unchanged
or a bounded excerpt with line numbers. Use grep on the reported device paths
for details. Only --wait expiry moves the command to the background.
--out streams raw bytes (default per stream: ${DEFAULT_TRANSFER_MAX_BYTES}).
Jobs write to /tmp/okou-remote/<device-id-or-thread-id>/<job-id>/{stdout,stderr,status.json}.`,
    )
    .action(
      withErrorHandler(
        async (
          command: string | undefined,
          options: TargetOptions & {
            readonly reason: string;
            readonly stdin?: boolean;
            readonly cwd?: string;
            readonly wait?: number;
            readonly maxOutput?: number;
            readonly maxTransfer?: number;
            readonly out?: string;
          },
        ) => {
          let resolvedCommand: string;
          if (options.stdin) {
            if (command !== undefined) {
              throw new Error(
                "Pass either a <command> argument or --stdin, not both.",
              );
            }
            resolvedCommand = await readStdinCommand();
            if (resolvedCommand.trim().length === 0) {
              throw new Error("Stdin command is empty.");
            }
          } else {
            if (command === undefined) {
              throw new Error(
                "Provide a <command> argument or pass --stdin to read the command from stdin.",
              );
            }
            resolvedCommand = command;
          }
          const target = await resolveTarget(options);
          if (target.device) assertDeviceAccess(target.device, "exec");
          assertCapability("computer-use:shell:write", "Remote exec");
          const outcome = await runDesktopRemoteExec({
            ...(target.device
              ? { deviceId: target.device.id, ...daemonService(target.device) }
              : { threadId: target.threadId }),
            command: resolvedCommand,
            cwd: options.cwd,
            reason: options.reason,
            waitSeconds: options.wait,
            maxOutputBytes: options.maxOutput,
            maxTransferBytes: options.maxTransfer,
            outFile: options.out,
          });
          process.exitCode = outcome.exitCode;
        },
      ),
    );

  const files = remote
    .command("__fs", { hidden: true })
    .description("Internal native file transfer comparison");

  for (const direction of ["upload", "download"] as const) {
    const upload = direction === "upload";
    const action = upload ? "Upload" : "Download";
    for (const parent of [remote, files]) {
      const native = parent === files;
      const command = parent
        .command(direction)
        .description(
          native
            ? `${action} a file or directory via svc:fs to an exact path`
            : `${action} a file or directory ${upload ? "to" : "from"} a Sandbox via svc:fs (exact path) or a Desktop/Node via rsync (requires exec and, on managed nodes, fs)`,
        )
        .addOption(new LegacyDeviceOption())
        .option("--device-id <id>", deviceIdHelp)
        .option("--thread-id <id>", threadIdHelp)
        .requiredOption(
          "--reason <reason>",
          "Short description shown as the entry title in Desktop Logs (1–200 characters)",
          parseReason,
        )
        .argument(
          upload ? "<local-path>" : "<remote-path>",
          upload
            ? "Local source file or directory"
            : "Source path on the remote computer",
        )
        .argument(
          upload ? "<remote-path>" : "<local-path>",
          upload
            ? "Destination path on the remote computer"
            : "Local destination path in the sandbox",
        );
      if (native)
        command.option("--stats", "Print native transfer statistics as JSON");
      command.action(
        withErrorHandler(
          async (
            sourcePath: string,
            destinationPath: string,
            options: TargetOptions & {
              readonly reason: string;
              readonly stats?: boolean;
            },
          ) => {
            const target = await resolveTarget(options);
            if (target.device)
              assertDeviceAccess(target.device, native ? "fs" : "transfer");
            assertCapability("computer-use:shell:write", `Remote ${direction}`);
            if (native || !target.device) {
              await runFileTransfer({
                ...(target.device
                  ? { deviceId: target.device.id }
                  : { threadId: target.threadId }),
                direction,
                reason: options.reason,
                local: upload ? sourcePath : destinationPath,
                remote: upload ? destinationPath : sourcePath,
                stats: options.stats,
              });
              if (options.stats) return;
            } else {
              await runDesktopRemoteRsync({
                deviceId: target.device.id,
                direction,
                reason: options.reason,
                sourcePath,
                destinationPath,
              });
            }
            console.log(`${action}ed ${sourcePath} -> ${destinationPath}`);
          },
        ),
      );
    }
  }

  remote
    .command("pipe")
    .description(
      "Forward a loopback port via --device-id (Desktop/Node) or --thread-id (Sandbox port or agent)",
    )
    .option("--thread-id <id>", threadIdHelp)
    .option(
      "--service <target>",
      "With --thread-id use svc:network (default) for loopback TCP, svc:agent:context for read-only Context or svc:agent for a custom publisher.",
    )
    .addOption(new LegacyDeviceOption())
    .option("--device-id <id>", deviceIdHelp)
    .requiredOption(
      "--reason <reason>",
      "Short description shown as the entry title in Desktop Logs (1–200 characters)",
      parseReason,
    )
    .argument("<port>", "Sandbox port to listen on (127.0.0.1)", parsePort)
    .option(
      "--remote-host <host>",
      "Hostname or IP to connect to from the remote computer",
      parseRemoteHost,
      "127.0.0.1",
    )
    .option(
      "--remote-port <port>",
      "Destination TCP port; defaults to <port>",
      parsePort,
    )
    .action(
      withErrorHandler(async (port: number, options: PipeOptions) => {
        validatePipeTarget(options);
        const destination = options.remotePort ?? port;
        const address =
          options.service && options.service !== "svc:network"
            ? options.service
            : `${options.remoteHost}:${destination}`;
        const log = (message: string) => {
          console.error(`okou remote pipe: ${message}`);
        };
        const target = await resolveTarget(options);
        if (!target.device) {
          if (options.remoteHost !== "127.0.0.1")
            throw new Error("Sandbox pipes only support 127.0.0.1.");
          const peer = await openThreadTunnel(
            target.threadId,
            options.service ?? "svc:network",
          );
          return runTunnelForward(
            peer,
            "sandbox",
            port,
            address,
            log,
            options.reason,
          );
        }
        const resolved = target.device;
        assertDeviceAccess(resolved, "forward");
        assertCapability("computer-use:shell:write", "Remote pipe");
        await requestDaemon(
          resolved.id,
          { type: "forward", port, address, reason: options.reason },
          () => {
            log(
              `forwarding 127.0.0.1:${port} -> computer ${address}; press Ctrl+C to stop`,
            );
          },
        );
      }),
    );

  remote
    .command("publish-acp-context", { hidden: true })
    .option("--home <dir>", "Antigravity CLI data directory")
    .option("--session <id>", "Active Antigravity session ID")
    .option(
      "--since-ms <ms>",
      "Ignore pre-existing resumed session subagents older than this epoch timestamp",
      (value) => {
        return parsePositiveInt(value, "--since-ms");
      },
    )
    .action(
      withErrorHandler(
        async (options: {
          readonly home?: string;
          readonly session?: string;
          readonly sinceMs?: number;
        }) => {
          if (!canPublishSandbox())
            throw new Error("Sandbox publication is disabled");
          const controller = new AbortController();
          const subagents =
            options.home && options.session
              ? {
                  dataDir: options.home,
                  sessionId: options.session,
                  sinceMs: options.sinceMs,
                }
              : undefined;
          const context = acpContextService(
            process.stdin,
            () => {
              return controller.abort();
            },
            controller.signal,
            subagents,
          );
          await publishSandbox(
            {
              ports: [],
              context,
              log: console.error,
              ready: () => {
                return undefined;
              },
            },
            controller.signal,
          );
        },
      ),
    );

  remote
    .command("publish-context", { hidden: true })
    .argument("<home>")
    .argument("<thread>")
    .option("--claude", "Read a Claude Code session")
    .action(
      withErrorHandler(
        async (home: string, thread: string, options: { claude?: boolean }) => {
          if (!canPublishSandbox())
            throw new Error("Sandbox publication is disabled");
          await publishSandbox(
            {
              context: contextService(
                home,
                thread,
                options.claude,
                process.stdin,
              ),
              ports: [],
              log: console.error,
              ready: () => {
                return undefined;
              },
            },
            new AbortController().signal,
          );
        },
      ),
    );

  remote
    .command("publish", {
      hidden: !canPublishSandbox(),
    })
    .description(
      "Register selected loopback services on this Sandbox node until stopped or the Run ends",
    )
    .option(
      "--port <port>",
      "Register a local TCP port, repeat for multiple ports",
      (value: string, ports: number[]) => {
        return [...ports, parsePort(value)];
      },
      [],
    )
    .option(
      "--agent-port <port>",
      "Register a local Agent service only as svc:agent",
      parsePort,
    )
    .option(
      "--json",
      "Print the Thread ID when available, Run ID and targets as JSON",
    )
    .action(
      withErrorHandler(
        async (options: {
          port: number[];
          agentPort?: number;
          json?: boolean;
        }) => {
          if (!canPublishSandbox()) {
            throw new Error(
              "Run this command inside a Sandbox with the sandbox-node:publish capability.",
            );
          }
          const controller = new AbortController();
          const stop = () => {
            return controller.abort();
          };
          process.once("SIGINT", stop);
          process.once("SIGTERM", stop);
          try {
            await publishSandbox(
              {
                ports: options.port,
                agentPort: options.agentPort,
                log: (message) => {
                  return console.error(message);
                },
                ready: (runId, targets, threadId) => {
                  console.log(
                    options.json
                      ? JSON.stringify({ threadId, runId, targets })
                      : "Registered " +
                          targets.join(", ") +
                          " on Thread " +
                          threadId +
                          ". Keep this process running to stay connected.",
                  );
                },
              },
              controller.signal,
            );
          } finally {
            process.off("SIGINT", stop);
            process.off("SIGTERM", stop);
          }
        },
      ),
    );

  remote
    .command("__daemon", { hidden: true })
    .description("Internal detached tunnel daemon for a remote connection")
    .argument("<device-id>", deviceIdHelp)
    .argument("<service>", "Service session")
    .action(
      withErrorHandler(async (deviceId: string, service: string) => {
        await runRemoteDaemonProcess(deviceId, service);
      }),
    );

  remote
    .command("__rsh", { hidden: true })
    .description("Internal rsync stdio transport bridge")
    .allowUnknownOption(true)
    .argument("[args...]", "Arguments supplied by local rsync")
    .action(async (args: string[]) => {
      const code = await runRemoteRshBridge(args);
      process.exitCode = code;
    });

  return remote;
}

export const remoteCommand = createRemoteCommand();
