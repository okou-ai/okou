import { setTimeout as sleep } from "node:timers/promises";
import {
  hasComputerUpdate,
  stableComputerVersion,
} from "@okouai/api-contracts/validators/computer-version";
import { networkQuality } from "@okouai/core/node-tunnel/network-quality";
import { nodeTunnelServicesSchema } from "@okouai/api-contracts/contracts/node-tunnel";
import { delegateNodePipe } from "../lib/api/domains/node-tunnel";

import { REMOTE_GUIDE } from "./remote-guide";
import { randomUUID } from "node:crypto";
import { isIPv6, type Server } from "node:net";
import { remoteDevicesContract } from "@okouai/api-contracts/contracts/remote-devices";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  readDirectoryItem,
  computerServicePolicy,
  computerServiceSchema,
  remoteApprovalScope,
  remoteDeviceApprovalSchema,
  deviceApprovalKey,
  type ApprovalService,
} from "@okouai/api-contracts/validators/remote-device-approval";
import { Command, InvalidArgumentError } from "commander";
import { uuid } from "zod";
import { getClientConfig, handleError } from "../lib/api/core/client-factory";
import { decodeSandboxTokenPayload } from "../lib/api/sandbox-token";
import { withErrorHandler } from "../lib/command/with-error-handler";
import {
  DEFAULT_DISPLAY_MAX_BYTES,
  DEFAULT_EXEC_WAIT_SECONDS,
  DEFAULT_TRANSFER_MAX_BYTES,
} from "../lib/remote/job";
import { getPlatformOrigin } from "../lib/platform-url";
import {
  runRemoteDaemonProcess,
  requestDaemon,
  resourceSnapshot,
} from "../lib/remote/daemon";
import { contextService, acpContextService } from "../lib/remote/agent-context";
import { publishSandbox } from "../lib/remote/sandbox-node";
import {
  openCliTunnel,
  openSandboxTunnel,
  type CliTunnel,
} from "../lib/remote/tunnel";
import { serveTunnelForward } from "../lib/remote/tunnel-forward";
import { runDesktopRemoteExec } from "../lib/remote/exec-client";
import {
  runDesktopRemoteRsync,
  runRemoteRshBridge,
} from "../lib/remote/rsync-client";
import { finalizeActionUrl } from "./connector/action-url";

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
  const connections = devices.map((item) => {
    const [connection] = item.connections;
    if (
      item.connections.length !== 1 ||
      !connection ||
      connection.id !== item.id
    ) {
      throw new Error(
        "Remote device directory returned an invalid connection identity",
      );
    }
    const {
      id,
      accessAllowed,
      accessExpiresAt,
      services,
      unifiedAccess,
      managed,
      sharedWithMe,
      sharing,
      status,
      ablyLatencyMs,
    } = readDirectoryItem(item);
    return {
      id,
      serviceSessions: item.serviceSessions,
      software: item.software,
      kind: connection.kind,
      displayName: connection.displayName,
      lastSeenAt: connection.lastSeenAt,
      status,
      ...(status === "online" && ablyLatencyMs !== undefined
        ? { ablyLatencyMs, networkQuality: networkQuality(ablyLatencyMs) }
        : {}),
      sharing,
      accessAllowed,
      accessExpiresAt,
      services,
      ...(unifiedAccess ? { unifiedAccess } : {}),
      ...(managed ? { managed } : {}),
      ...(sharedWithMe ? { sharedWithMe } : {}),
    };
  });
  return { chatThreadId, connections };
}

type ResolvedConnection = Awaited<
  ReturnType<typeof readDirectory>
>["connections"][number];

async function resolveConnection(
  connectionId: string,
  inspect = false,
): Promise<ResolvedConnection> {
  if (!uuid().safeParse(connectionId).success) {
    throw new Error(
      "Invalid connection ID. Use an exact connection UUID from `okou remote list --json`.",
    );
  }
  const { connections } = await readDirectory(
    inspect ? connectionId.toLowerCase() : undefined,
  );
  const match = connections.find((entry) => {
    return entry.id === connectionId.toLowerCase();
  });
  if (match) {
    return match;
  }
  throw new Error(
    `Connection ${connectionId} is unavailable in this Run. Run \`okou remote list --json\` to inspect authorized connections.`,
  );
}

async function updateComputer(id: string) {
  const device = await resolveConnection(id, true);
  if (device.kind !== "desktop" || device.sharedWithMe) {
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
    const host = await resolveConnection(deviceId, true);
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
  device: ResolvedConnection,
  requested: ApprovalService | undefined,
) {
  if (device.kind !== "desktop") {
    if (requested)
      throw new Error("This connection does not support service approvals.");
    return undefined;
  }
  if (!device.services || device.unifiedAccess) {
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

interface Delegation {
  readonly connectionId: string;
  readonly services?: string[];
  readonly service?: string;
  readonly operations?: string[];
}

function delegatedScopes({ service, operations, services }: Delegation) {
  if (services && (service !== undefined || operations)) {
    throw new Error(
      "Choose --service with --operations or use --services alone.",
    );
  }
  if (
    !services &&
    (!computerServiceSchema.safeParse(service).success || !operations)
  ) {
    throw new Error(
      "Choose --service control --operations fs or --service network --operations tcp.",
    );
  }
  const requested =
    services ??
    operations?.map((op) => {
      return op === "tcp" ? op : "svc:" + op;
    });
  const parsed = nodeTunnelServicesSchema.safeParse(requested);
  if (!parsed.success)
    throw new Error(
      "Specify unique operations from exec, fs, resources, meta or tcp.",
    );
  const network = service === "network" || services?.includes("tcp") === true;
  if (
    parsed.data.some((target) => {
      return (target === "tcp") !== network;
    })
  ) {
    throw new Error(
      "Delegate Control and Network separately. Only Network supports tcp.",
    );
  }
  return parsed.data;
}

function describePermissions(device: ResolvedConnection) {
  const {
    services,
    accessAllowed,
    accessExpiresAt,
    unifiedAccess,
    ...identity
  } = device;
  if (!services || unifiedAccess)
    return { ...identity, accessAllowed, accessExpiresAt };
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

function displayAccess(device: ResolvedConnection) {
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

function daemonService(connection: ResolvedConnection) {
  if (!connection.serviceSessions) return {};
  return {
    service: connection.sharedWithMe
      ? ("shared-control" as const)
      : ("control" as const),
  };
}

function describeConnection(device: ResolvedConnection) {
  const { displayName, id, status, ablyLatencyMs, networkQuality, sharing } =
    device;
  const parts = [`${displayName} (${id})`];
  if (status) parts.push(status);
  if (device.software) {
    parts.push(`${device.software.product} v${device.software.version}`);
  }
  if (ablyLatencyMs !== undefined)
    parts.push(`Ably ${ablyLatencyMs} ms (${networkQuality})`);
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
  resolved: ResolvedConnection,
  service: "exec" | "transfer" | "forward" | "resources",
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
    if (resolved.kind === "desktop")
      throw new Error(
        "Update this computer before requesting separate Control or Network access.",
      );
    throw new Error(
      `Device "${resolved.displayName}" (${resolved.id}) requires approval. Request access with \`okou remote request-access ${resolved.id} --reason "<purpose>" --callback-prompt "<next step>"\`.`,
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

export function createRemoteCommand(): Command {
  const remote = new Command("remote").description(
    "Run commands, transfer files, forward ports, and manage access on Remote Devices",
  );

  remote
    .command("guide")
    .description("Read the macOS desktop control guide")
    .action(() => {
      console.log(REMOTE_GUIDE);
    });

  remote
    .command("list")
    .description(
      "List connections available to this Run with status, latency and sharing when available",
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
            "No connections are available in this Run. Sign in to Okou Desktop or run `okou-node login` on the target computer.",
          );
          return;
        }
        for (const device of connections) {
          console.log(`${device.kind}: ${describeConnection(device)}`);
        }
        console.log(
          "Use --connection-id for exec, upload, download, resources and pipe. Request Control with okou remote request-access <id>. For TCP forwarding only, add --service network. Respect deny.",
        );
      }),
    );

  remote
    .command("resources")
    .description(
      "Read a single machine resource snapshot from an authorized Desktop or Okou Node",
    )
    .requiredOption(
      "--connection-id <id>",
      "Exact connection ID from okou remote list --json",
    )
    .requiredOption(
      "--reason <reason>",
      "Purpose of this resource check",
      parseReason,
    )
    .option("--json", "Print compact JSON")
    .action(
      withErrorHandler(
        async (options: {
          readonly connectionId: string;
          readonly reason: string;
          readonly json?: boolean;
        }) => {
          const resolved = await resolveConnection(options.connectionId);
          assertDeviceAccess(resolved, "resources");
          assertCapability("computer-use:shell:write", "Remote resources");
          const snapshot = async () => {
            if (resolved.serviceSessions)
              return requestDaemon(resolved.id, {
                type: "resources",
                reason: options.reason,
              });
            const tunnel = await openCliTunnel({
              connectionId: resolved.id,
              services: ["svc:resources"],
            });
            try {
              return await resourceSnapshot(tunnel, options.reason);
            } finally {
              tunnel.close("Resource snapshot complete");
            }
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
    .description(
      "Show connection access, status, latency and sharing when available",
    )
    .argument("<connection-id>")
    .option("--json")
    .action(
      withErrorHandler(async (id: string, options: { json?: boolean }) => {
        const connection = await resolveConnection(id, true);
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
    .argument("<connection-id>")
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
    .argument("<connection-id>")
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
    .argument("<connection-id>")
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
    .description(
      "Ask the current user for one hour of Control or Network access across chats",
    )
    .argument(
      "<connection-id>",
      "Exact connection ID from okou remote list --json",
    )
    .option(
      "--service <service>",
      "control (default) for computer access or network for TCP forwarding only.",
    )
    .requiredOption(
      "--reason <reason>",
      "Why the task needs this device (1–500 characters)",
    )
    .option(
      "--callback-prompt <prompt>",
      "Required. Describe the task and next step after approval (max 200 characters)",
    )
    .option("--json", "Print the exact review URL as JSON")
    .action(
      withErrorHandler(
        async (
          deviceId: string,
          options: {
            readonly reason: string;
            readonly service?: string;
            readonly callbackPrompt?: string;
            readonly json?: boolean;
          },
        ) => {
          const action = remoteDeviceApprovalSchema.parse({
            deviceId: deviceId.toLowerCase(),
            service: options.service,
            actionId: randomUUID(),
            reason: options.reason,
          });
          const { chatThreadId, connections } = await readDirectory();
          const device = connections.find(({ id }) => {
            return id === action.deviceId;
          });
          if (!device) {
            throw new Error(
              "Remote Device is unavailable in this Run. Select an exact ID from okou remote list --json.",
            );
          }
          const service = approvalService(device, action.service);
          const url = new URL(
            `/chats/${chatThreadId}`,
            await getPlatformOrigin(),
          );
          url.searchParams.set(deviceApprovalKey, device.id);
          if (service) url.searchParams.set("remoteService", service);
          url.searchParams.set("reason", action.reason);
          url.searchParams.set("actionId", action.actionId);
          const authorizationUrl = finalizeActionUrl(
            url,
            options.callbackPrompt,
            () => {
              return chatThreadId;
            },
          );
          if (options.json) {
            console.log(
              JSON.stringify({
                connectionId: device.id,
                displayName: device.displayName,
                authorizationUrl,
              }),
            );
            return;
          }
          console.log(
            `Review one hour of ${service === "network" ? "Network" : service ? "Control" : "device"} access to ${device.displayName}:`,
          );
          console.log(authorizationUrl);
          console.log(
            "Share this exact URL in the current Chat and end the turn. Approval starts the next round.",
          );
        },
      ),
    );

  remote
    .command("exec")
    .description("Execute a command on a Desktop/Node connection")
    .requiredOption(
      "--connection-id <id>",
      "Exact Desktop connection ID from okou remote list --json",
    )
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
For a thread workspace, use --cwd with its folder. The command runs as the real device user, outside sandbox isolation. Files do not sync automatically. Check conflicts before copying and exclude local dependencies, builds and secrets. Shell deletes bypass Trash. Stop remote servers separately after forwarding.
Routes automatically by --connection-id (Desktop/Node over node tunnel).
Wait for exit even when output is large. The device returns small text unchanged
or a bounded excerpt with line numbers. Use grep on the reported device paths
for details. Only --wait expiry moves the command to the background.
--out streams raw bytes (default per stream: ${DEFAULT_TRANSFER_MAX_BYTES}).
Jobs write to /tmp/okou-remote/<connection-id>/<job-id>/{stdout,stderr,status.json}.`,
    )
    .action(
      withErrorHandler(
        async (
          command: string | undefined,
          options: {
            readonly connectionId: string;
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
          const resolved = await resolveConnection(options.connectionId);
          assertDeviceAccess(resolved, "exec");
          if (resolved.kind === "desktop") {
            assertCapability("computer-use:shell:write", "Desktop remote exec");
            const outcome = await runDesktopRemoteExec({
              connectionId: resolved.id,
              ...daemonService(resolved),
              command: resolvedCommand,
              cwd: options.cwd,
              reason: options.reason,
              waitSeconds: options.wait,
              maxOutputBytes: options.maxOutput,
              maxTransferBytes: options.maxTransfer,
              outFile: options.out,
            });
            process.exitCode = outcome.exitCode;
            return;
          }
          throw new Error(
            `\`okou remote exec\` is supported for Desktop connections, not "${resolved.kind}".`,
          );
        },
      ),
    );

  remote
    .command("upload")
    .description(
      "Upload a file or directory to a Desktop/Node connection via rsync (requires exec and, on managed nodes, fs)",
    )
    .requiredOption(
      "--connection-id <id>",
      "Exact Desktop connection ID from okou remote list --json",
    )
    .requiredOption(
      "--reason <reason>",
      "Short description shown as the entry title in Desktop Logs (1–200 characters)",
      parseReason,
    )
    .argument("<local-path>", "Local source file (or directory for Desktop)")
    .argument("<remote-path>", "Destination path on the remote computer")
    .action(
      withErrorHandler(
        async (
          localPath: string,
          remotePath: string,
          options: {
            readonly connectionId: string;
            readonly reason: string;
          },
        ) => {
          const resolved = await resolveConnection(options.connectionId);
          assertDeviceAccess(resolved, "transfer");
          if (resolved.kind === "desktop") {
            assertCapability(
              "computer-use:shell:write",
              "Desktop remote upload",
            );
            await runDesktopRemoteRsync({
              connectionId: resolved.id,
              ...daemonService(resolved),
              direction: "upload",
              sourcePath: localPath,
              destinationPath: remotePath,
              reason: options.reason,
            });
            console.log(`Uploaded ${localPath} -> ${remotePath}`);
            return;
          }
          throw new Error(
            `\`okou remote upload\` is supported for Desktop connections, not "${resolved.kind}".`,
          );
        },
      ),
    );

  remote
    .command("download")
    .description(
      "Download a file or directory from a Desktop/Node connection via rsync (requires exec and, on managed nodes, fs)",
    )
    .requiredOption(
      "--connection-id <id>",
      "Exact Desktop connection ID from okou remote list --json",
    )
    .requiredOption(
      "--reason <reason>",
      "Short description shown as the entry title in Desktop Logs (1–200 characters)",
      parseReason,
    )
    .argument("<remote-path>", "Source path on the remote computer")
    .argument("<local-path>", "Local destination path in the sandbox")
    .action(
      withErrorHandler(
        async (
          remotePath: string,
          localPath: string,
          options: {
            readonly connectionId: string;
            readonly reason: string;
          },
        ) => {
          const resolved = await resolveConnection(options.connectionId);
          assertDeviceAccess(resolved, "transfer");
          if (resolved.kind === "desktop") {
            assertCapability(
              "computer-use:shell:write",
              "Desktop remote download",
            );
            await runDesktopRemoteRsync({
              connectionId: resolved.id,
              ...daemonService(resolved),
              direction: "download",
              sourcePath: remotePath,
              destinationPath: localPath,
              reason: options.reason,
            });
            console.log(`Downloaded ${remotePath} -> ${localPath}`);
            return;
          }
          throw new Error(
            `\`okou remote download\` is supported for Desktop connections, not "${resolved.kind}".`,
          );
        },
      ),
    );

  remote
    .command("delegate")
    .description(
      "Issue a short-lived JWT for okou-node pipe. Pipe stdout directly to the client over a trusted channel.",
    )
    .requiredOption("--connection-id <id>", "Target node connection ID")
    .option("--service <service>", "control or network")
    .option(
      "--operations <names...>",
      "Limit control to exec, fs, resources or meta. Network supports tcp only.",
    )
    .option("--services <scopes...>", "Legacy exact scopes within one service")
    .action(
      withErrorHandler(async (options: Delegation) => {
        if (process.stdout.isTTY)
          throw new Error(
            "Pipe stdout to okou-node pipe. Do not display the ticket.",
          );
        assertCapability("computer-use:shell:write", "Node delegation");
        const ticket = await delegateNodePipe({
          connectionId: uuid().parse(options.connectionId),
          services: delegatedScopes(options),
        });
        process.stdout.write(ticket + "\n");
      }),
    );

  remote
    .command("pipe")
    .description(
      "Forward a loopback port via --connection-id (Desktop/Node) or --run-id (Sandbox port or agent)",
    )
    .option(
      "--run-id <id>",
      "Another active Run of yours in this organization. TCP requires okou remote publish --port.",
    )
    .option(
      "--service <target>",
      "Use svc:agent with --run-id for the active agent service (normally read-only context). Requires chat-event:write.",
    )
    .option(
      "--connection-id <id>",
      "Exact Desktop connection ID from okou remote list --json",
    )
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
      withErrorHandler(
        async (
          port: number,
          options: {
            readonly connectionId?: string;
            readonly runId?: string;
            readonly service?: string;
            readonly reason: string;
            readonly remoteHost: string;
            readonly remotePort?: number;
          },
        ) => {
          if (options.service !== undefined) {
            if (options.service !== "svc:agent" || options.runId === undefined)
              throw new Error("Use --service svc:agent with --run-id.");
            if (options.remotePort !== undefined)
              throw new Error("Choose either --service or --remote-port.");
          }
          const destination = options.remotePort ?? port;
          const address =
            options.service ?? `${options.remoteHost}:${destination}`;
          const log = (message: string) => {
            console.error(`okou remote pipe: ${message}`);
          };
          if (options.runId !== undefined) {
            if (options.connectionId !== undefined)
              throw new Error("Choose either --run-id or --connection-id.");
            if (options.remoteHost !== "127.0.0.1")
              throw new Error("Sandbox pipes only support 127.0.0.1.");
            if (!uuid().safeParse(options.runId).success)
              throw new Error("Expected a Run UUID for --run-id.");
            assertCapability(
              options.service ? "chat-event:write" : "sandbox-node:publish",
              "Sandbox pipe",
            );
            const peer = await openSandboxTunnel(
              options.runId,
              options.service ?? destination,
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
          if (!options.connectionId)
            throw new Error("Specify --run-id or --connection-id.");
          const resolved = await resolveConnection(options.connectionId);
          assertDeviceAccess(resolved, "forward");
          if (resolved.kind !== "desktop") {
            throw new Error(
              `\`okou remote pipe\` is only supported for Desktop/Node connections, not "${resolved.kind}".`,
            );
          }
          assertCapability("computer-use:shell:write", "Desktop remote pipe");
          if (resolved.serviceSessions) {
            await requestDaemon(
              resolved.id,
              { type: "forward", port, address, reason: options.reason },
              () => {
                log(
                  `forwarding 127.0.0.1:${port} -> computer ${address}; press Ctrl+C to stop`,
                );
              },
            );
            return;
          }
          const tunnel = await openCliTunnel({
            connectionId: resolved.id,
            services: ["tcp"],
            log,
          });
          await runTunnelForward(
            tunnel,
            "computer",
            port,
            address,
            log,
            options.reason,
          );
        },
      ),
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
    .option("--json", "Print the Run ID and registered targets as JSON")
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
                ready: (runId, targets) => {
                  console.log(
                    options.json
                      ? JSON.stringify({ runId, targets })
                      : "Registered " +
                          targets.join(", ") +
                          " on Run " +
                          runId +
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
    .description(
      "Internal detached relay daemon for a remote Desktop connection",
    )
    .argument("<connection-id>", "Desktop connection ID")
    .argument("[service]", "Service session")
    .action(
      withErrorHandler(async (connectionId: string, service?: string) => {
        await runRemoteDaemonProcess(connectionId, service);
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
