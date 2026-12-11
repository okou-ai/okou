import { command, computed, type Computed } from "ccstate";
import { publishSshClientInvalidation } from "./ssh-client-invalidation.service";
import {
  sshHostKeySchema,
  type RunnerSshResolveRequest,
  type RunnerSshPinRequest,
  type RunnerSshPinResponse,
  runnerSshAccessResolvedSchema,
  type RunnerSshResolveResponse,
  type RunnerSshObservationRequest,
  runnerSshTailscaleResolvedSchema,
} from "@okouai/api-contracts/contracts/runner-ssh";
import { cloudflareAccessConfigs } from "@okouai/db/schema/cloudflare-access-config";
import { tailscaleConfigs } from "@okouai/db/schema/tailscale-config";
import { activeAgentRuns } from "@okouai/db/schema/active-agent-run";
import {
  sshConnectionNeedsRebind,
  sshConnections,
} from "@okouai/db/runtime/ssh-connection";
import { sshCredentials } from "@okouai/db/schema/ssh-credential";
import { and, eq, or, sql, isNotNull } from "drizzle-orm";

import { pgBooleanDecoder } from "../../lib/db-structured-result";
import { nowDate } from "../../lib/time";
import { db$ } from "../external/db";
import { decryptStoredSecretValue } from "./crypto.utils";
import { commitRunnerSshPinAttempt$ } from "./runner-ssh-pin.service";
import { commitRunnerSshObservationAttempt$ } from "./runner-ssh-observation.service";
import { runThreadSshAccess } from "./run-thread-remote-access.service";
import { remoteDeviceMode } from "./remote-device-access";
import { sshCreationTimestamp } from "./remote-connection-creation-timestamp.utils";

interface RunnerSshContext {
  readonly runId: string;
  readonly supportsDevicePolicy?: boolean;
}
type SshResolveInput = RunnerSshResolveRequest & RunnerSshContext;
type SshPinInput = RunnerSshPinRequest & RunnerSshContext;
type SshObservationInput = RunnerSshObservationRequest & RunnerSshContext;
const unavailable = Object.freeze({ outcome: "unavailable" as const });

// Shared schema selections and predicates are pure data, never query executors.
const connectionFields = Object.freeze({
  id: sshConnections.id,
  orgId: activeAgentRuns.orgId,
  userId: activeAgentRuns.userId,
  remoteDeviceMode: remoteDeviceMode(activeAgentRuns),
  host: sshConnections.host,
  port: sshConnections.port,
  username:
    sql`CASE WHEN ${sshConnections.connectionMode} = 'tailscale_ssh' THEN ${sshConnections.tailscaleSshUsername} ELSE ${sshCredentials.username} END`.mapWith(
      sshCredentials.username,
    ),
  authMethod: sshCredentials.authMethod,
  encryptedPassword: sshCredentials.encryptedPassword,
  generation: sshConnections.generation,
  createdAt: sshCreationTimestamp,
  algorithm: sshConnections.learnedHostKeyAlgorithm,
  fingerprint: sshConnections.learnedHostKeyFingerprint,
  encryptedPrivateKey: sshCredentials.encryptedPrivateKey,
  encryptedPassphrase: sshCredentials.encryptedPassphrase,
  connectionMode: sshConnections.connectionMode,
  accessId: sshConnections.cloudflareAccessId,
  tailscaleId: sshConnections.tailscaleId,
  tailscale: {
    id: tailscaleConfigs.id,
    generation: tailscaleConfigs.generation,
    tags: tailscaleConfigs.tags,
    encryptedClientId: tailscaleConfigs.encryptedClientId,
    encryptedClientSecret: tailscaleConfigs.encryptedClientSecret,
  },
  needsRebind: sshConnectionNeedsRebind,
  access: {
    id: cloudflareAccessConfigs.id,
    generation: cloudflareAccessConfigs.generation,
    encryptedClientId: cloudflareAccessConfigs.encryptedClientId,
    encryptedClientSecret: cloudflareAccessConfigs.encryptedClientSecret,
  },
});
const credentialAuthority = and(
  eq(sshCredentials.id, sshConnections.credentialId),
  eq(sshCredentials.orgId, activeAgentRuns.orgId),
  eq(sshCredentials.userId, activeAgentRuns.userId),
);
const cloudflareAuthority = and(
  eq(cloudflareAccessConfigs.id, sshConnections.cloudflareAccessId),
  eq(cloudflareAccessConfigs.orgId, activeAgentRuns.orgId),
  or(
    eq(cloudflareAccessConfigs.scope, "organization"),
    and(
      eq(cloudflareAccessConfigs.scope, "personal"),
      eq(cloudflareAccessConfigs.userId, activeAgentRuns.userId),
    ),
  ),
);
const tailscaleAuthority = and(
  eq(tailscaleConfigs.id, sshConnections.tailscaleId),
  eq(tailscaleConfigs.orgId, activeAgentRuns.orgId),
  or(
    eq(tailscaleConfigs.scope, "organization"),
    and(
      eq(tailscaleConfigs.scope, "personal"),
      eq(tailscaleConfigs.userId, activeAgentRuns.userId),
    ),
  ),
);
function connectionAuthority(input: SshResolveInput) {
  return and(
    eq(sshConnections.id, input.connectionId),
    eq(sshConnections.orgId, activeAgentRuns.orgId),
    eq(sshConnections.userId, activeAgentRuns.userId),
  );
}
function runAuthority(input: SshResolveInput) {
  return and(
    eq(activeAgentRuns.runId, input.runId),
    eq(activeAgentRuns.status, "running"),
    eq(activeAgentRuns.runnerId, input.runnerIdentity.runnerId),
    eq(
      activeAgentRuns.runnerHeartbeatGeneration,
      input.runnerIdentity.heartbeatGeneration,
    ),
    runThreadSshAccess(sshConnections, input.supportsDevicePolicy === true),
  );
}

export const checkRunnerSsh$ = command(
  async (
    { get },
    input: SshResolveInput & {
      readonly expectedGeneration: number;
      readonly expectedCreatedAt: string;
    },
    signal: AbortSignal,
  ) => {
    const [row] = await get(db$)
      .select({
        configurationMatches:
          sql`${sshConnections.generation} = ${input.expectedGeneration}
          AND ${sshConnections.createdAt} = ${input.expectedCreatedAt}::timestamp`.mapWith(
            pgBooleanDecoder,
          ),
      })
      .from(activeAgentRuns)
      .innerJoin(sshConnections, connectionAuthority(input))
      .where(runAuthority(input));
    signal.throwIfAborted();
    if (!row) {
      return unavailable;
    }
    return {
      outcome: row.configurationMatches
        ? ("valid" as const)
        : ("configuration_changed" as const),
    };
  },
);

// Connect the request dependency once, before route commands execute. The
// joined snapshot is the JIT handoff; KMS never runs under authority locks.
export function createCurrentRunnerSshConnection(
  input$: Computed<Promise<SshResolveInput | null>>,
) {
  return computed(async (get) => {
    const input = await get(input$);
    if (!input) {
      return null;
    }
    const [row] = await get(db$)
      .select(connectionFields)
      .from(activeAgentRuns)

      .innerJoin(sshConnections, connectionAuthority(input))
      .leftJoin(sshCredentials, credentialAuthority)
      .leftJoin(cloudflareAccessConfigs, cloudflareAuthority)
      .leftJoin(tailscaleConfigs, tailscaleAuthority)
      .where(
        and(
          runAuthority(input),
          or(
            eq(sshConnections.connectionMode, "tailscale_ssh"),
            isNotNull(sshCredentials.id),
          ),
        ),
      );
    return row ?? null;
  });
}
type Connection = NonNullable<
  Awaited<
    ReturnType<ReturnType<typeof createCurrentRunnerSshConnection>["read"]>
  >
>;

function availableConnection(row: Connection | null | undefined) {
  if (!row || row.needsRebind) {
    return null;
  }
  // An admitted binding can outlive config visibility; later requests are denied.
  if (
    (row.connectionMode === "tailscale" ||
      row.connectionMode === "tailscale_ssh") &&
    (row.tailscale === null || row.tailscaleId === null)
  ) {
    return null;
  }
  if (
    row.connectionMode === "cloudflare_access" &&
    (row.access === null || row.accessId === null)
  ) {
    return null;
  }
  return row;
}
function learnedHostKey(row: {
  readonly algorithm: string | null;
  readonly fingerprint: string | null;
}) {
  if (row.algorithm === null && row.fingerprint === null) {
    return null;
  }
  return sshHostKeySchema.parse({
    algorithm: row.algorithm,
    fingerprint: row.fingerprint,
  });
}

async function decryptTailscaleAuthority(row: Connection) {
  if (
    row.connectionMode !== "tailscale" &&
    row.connectionMode !== "tailscale_ssh"
  ) {
    return null;
  }
  const network = row.tailscale;
  if (network === null) {
    throw new Error("SSH Tailscale configuration is missing");
  }
  return {
    configId: network.id,
    generation: network.generation,
    tags: network.tags,
    clientId: await decryptStoredSecretValue(network.encryptedClientId),
    clientSecret: await decryptStoredSecretValue(network.encryptedClientSecret),
  };
}

// Decryption follows the request's cancellation, so this semantic handoff stays
// in a command. Its only input is the captured joined record, never a DB handle.
export const resolveRunnerSsh$ = command(
  async (
    _,
    selected: Connection | null,
    signal: AbortSignal,
  ): Promise<RunnerSshResolveResponse> => {
    signal.throwIfAborted();
    const row = availableConnection(selected);
    if (!row) {
      return unavailable;
    }
    const hostKey = learnedHostKey(row);
    const common = {
      host: row.host,
      port: row.port,
      username: row.username,
      generation: row.generation,
      learnedHostKey: hostKey,
    };
    const tailscaleCredentials = await decryptTailscaleAuthority(row);
    signal.throwIfAborted();
    if (row.connectionMode === "tailscale_ssh") {
      if (
        row.port !== 22 ||
        tailscaleCredentials === null ||
        row.authMethod !== null
      ) {
        throw new Error("Invalid Tailscale SSH identity");
      }
      return {
        outcome: "resolved_tailscale_ssh",
        ...common,
        port: 22,
        tailscale: tailscaleCredentials,
      };
    }
    const access =
      row.connectionMode === "cloudflare_access" ? row.access : null;
    const accessCredentials =
      access === null
        ? null
        : {
            configId: access.id,
            generation: access.generation,
            clientId: await decryptStoredSecretValue(access.encryptedClientId),
            clientSecret: await decryptStoredSecretValue(
              access.encryptedClientSecret,
            ),
          };
    signal.throwIfAborted();
    if (row.authMethod === "password") {
      if (
        row.encryptedPassword === null ||
        row.encryptedPrivateKey !== null ||
        row.encryptedPassphrase !== null
      ) {
        throw new Error("SSH password credential has an invalid stored shape");
      }
      const password = await decryptStoredSecretValue(row.encryptedPassword);
      signal.throwIfAborted();
      if (tailscaleCredentials) {
        return runnerSshTailscaleResolvedSchema.parse({
          outcome: "resolved_tailscale",
          ...common,
          tailscale: tailscaleCredentials,
          authentication: { method: "password", password },
        });
      }
      if (accessCredentials) {
        return runnerSshAccessResolvedSchema.parse({
          outcome: "resolved_access",
          ...common,
          authentication: { method: "password", password },
          access: accessCredentials,
        });
      }
      return { outcome: "resolved_password", ...common, password };
    }
    if (row.encryptedPrivateKey === null || row.encryptedPassword !== null) {
      throw new Error("SSH private-key credential has an invalid stored shape");
    }
    const privateKey = await decryptStoredSecretValue(row.encryptedPrivateKey);
    signal.throwIfAborted();
    const passphrase =
      row.encryptedPassphrase === null
        ? null
        : await decryptStoredSecretValue(row.encryptedPassphrase);
    signal.throwIfAborted();
    if (tailscaleCredentials) {
      return runnerSshTailscaleResolvedSchema.parse({
        outcome: "resolved_tailscale",
        ...common,
        tailscale: tailscaleCredentials,
        authentication: { method: "private_key", privateKey, passphrase },
      });
    }
    if (accessCredentials) {
      return runnerSshAccessResolvedSchema.parse({
        outcome: "resolved_access",
        ...common,
        authentication: { method: "private_key", privateKey, passphrase },
        access: accessCredentials,
      });
    }
    return { outcome: "resolved", ...common, privateKey, passphrase };
  },
);

export const pinRunnerSsh$ = command(
  async (
    { set },
    args: { readonly input: SshPinInput; readonly initial: Connection | null },
    signal: AbortSignal,
  ): Promise<RunnerSshPinResponse> => {
    signal.throwIfAborted();
    const initial = availableConnection(args.initial);
    if (!initial) {
      return unavailable;
    }
    const result = await set(
      commitRunnerSshPinAttempt$,
      args.input,
      initial,
      signal,
    );
    signal.throwIfAborted();
    if (result.outcome === "pinned") {
      await publishSshClientInvalidation({
        orgId: initial.orgId,
        userId: initial.userId,
      });
    }
    signal.throwIfAborted();
    return result;
  },
);

function observationTime(initial: Connection, input: SshObservationInput) {
  if (
    initial.accessId === null &&
    input.failureReason !== null &&
    input.failureReason.startsWith("access_")
  ) {
    return null;
  }
  const observedAt = new Date(input.observedAt);
  // Fleet clocks must not poison future observation ordering.
  return observedAt.getTime() > nowDate().getTime() + 60_000
    ? null
    : observedAt;
}

export const recordRunnerSshObservation$ = command(
  async (
    { set },
    args: {
      readonly input: SshObservationInput;
      readonly initial: Connection | null;
    },
    signal: AbortSignal,
  ): Promise<{ readonly outcome: "recorded" | "ignored" | "unavailable" }> => {
    signal.throwIfAborted();
    const initial = availableConnection(args.initial);
    if (!initial) {
      return unavailable;
    }
    const observedAt = observationTime(initial, args.input);
    if (!observedAt) {
      return { outcome: "ignored" };
    }
    const result = await set(
      commitRunnerSshObservationAttempt$,
      args.input,
      initial,
      observedAt,
      signal,
    );
    signal.throwIfAborted();
    if (result.notify) {
      await publishSshClientInvalidation({
        orgId: initial.orgId,
        userId: initial.userId,
      });
    }
    signal.throwIfAborted();
    return { outcome: result.outcome };
  },
);
