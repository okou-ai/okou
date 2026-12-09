import {
  auditEventSql,
  auditDetailsSql,
  vncConnectionAuditSql,
} from "./audit-event-sql";
import type {
  CreateVncCredentialRequest,
  UpdateVncCredentialRequest,
  VncAuthentication,
  VncCredentialResponse,
  VncCredentialSelection,
} from "@okouai/api-contracts/contracts/vnc-credentials";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import {
  isVncKerberosMethod,
  kerberosPrincipalSchema,
  kerberosServicePrincipalSchema,
  sameKerberosPrincipal,
} from "@okouai/api-contracts/contracts/vnc-kerberos";
import { canonicalizeVncKerberos } from "./vnc-kerberos.service";
import { vncConnections } from "@okouai/db/schema/vnc-connection";
import { vncCredentials } from "@okouai/db/schema/vnc-credential";
import { and, asc, eq, exists, sql } from "drizzle-orm";
import { nowDate } from "../../lib/time";
import { logger } from "../../lib/log";
import { command } from "ccstate";
import { safeSqlStateCode } from "../../lib/pg-errors";
import { writeDb$ } from "../external/db";
import { settle, safeSync } from "../utils";
import { parseVncClientIdentity } from "./vnc-client-identity.service";
import { encryptStoredSecretValue } from "./crypto.utils";
import {
  isVncProfileCompatible,
  vncFailure,
  type VncResult,
} from "./vnc-configuration.utils";
import {
  inspectVncCreationId$,
  resolveVncCreationConflict$,
} from "./vnc-creation.service";
import type { VncOwner } from "./vnc-owner-lifecycle.service";
import { publishRemoteRunnerInvalidation$ } from "./remote-runtime-wakeup.service";

/** Discover references after commit, not from the pre-encryption snapshot.
 * A concurrent rebind/delete is revoked by its own host mutation. */
const notifyVncCredentialChange$ = command(
  async (
    { set },
    owner: VncOwner,
    credentialId: string,
    signal: AbortSignal,
  ) => {
    const hosts = await settle(
      set(writeDb$)
        .select({ id: vncConnections.id })
        .from(vncConnections)
        .where(
          and(
            eq(vncConnections.orgId, owner.orgId),
            eq(vncConnections.userId, owner.userId),
            eq(vncConnections.credentialId, credentialId),
          ),
        ),
    );
    signal.throwIfAborted();
    if (!hosts.ok) {
      logger("VncCredential").warn(
        "Failed to discover VNC credential invalidation references",
        {
          ...owner,
          credentialId,
          error: hosts.error,
        },
      );
      return;
    }
    await set(
      publishRemoteRunnerInvalidation$,
      {
        ...owner,
        connectionIds: hosts.value.map((host) => {
          return host.id;
        }),
      },
      "vnc",
    );
    signal.throwIfAborted();
  },
);

const vncCredentialMetadata = Object.freeze({
  id: vncCredentials.id,
  name: vncCredentials.name,
  username: vncCredentials.username,
  authMethod: vncCredentials.authMethod,
  revision: vncCredentials.revision,
  createdAt: vncCredentials.createdAt,
  updatedAt: vncCredentials.updatedAt,
  kerberosInitiator: vncCredentials.kerberosInitiator,
  kerberosService: vncCredentials.kerberosService,
  kerberosDeclaredExpiresAt: vncCredentials.kerberosDeclaredExpiresAt,
});
type Metadata = Pick<
  typeof vncCredentials.$inferSelect,
  keyof typeof vncCredentialMetadata
>;

function ownedCredential(owner: VncOwner, id: string) {
  return and(
    eq(vncCredentials.id, id),
    eq(vncCredentials.orgId, owner.orgId),
    eq(vncCredentials.userId, owner.userId),
  );
}

function referencingConnections(owner: VncOwner, credentialId: string) {
  return and(
    eq(vncConnections.credentialId, credentialId),
    eq(vncConnections.orgId, owner.orgId),
    eq(vncConnections.userId, owner.userId),
  );
}

function response(
  row: Metadata,
  hosts: VncCredentialResponse["hosts"],
): VncCredentialResponse {
  const common = {
    id: row.id,
    name: row.name,
    revision: row.revision,
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
    hosts,
  };
  if (isVncKerberosMethod(row.authMethod)) {
    const initiator = kerberosPrincipalSchema.parse(row.kerberosInitiator);
    if (row.authMethod === "qemu_kerberos_ticket") {
      if (row.kerberosDeclaredExpiresAt === null) {
        throw new Error("Stored Kerberos ticket has no declared expiry");
      }
      return {
        ...common,
        authMethod: row.authMethod,
        initiator,
        service: kerberosServicePrincipalSchema.parse(row.kerberosService),
        declaredExpiresAt: row.kerberosDeclaredExpiresAt,
      };
    }
    return { ...common, authMethod: row.authMethod, initiator };
  }
  if (
    row.authMethod === "username_password" ||
    row.authMethod === "qemu_scram_sha256" ||
    row.authMethod === "rsa_aes_username_password" ||
    row.authMethod === "apple_dh_username_password" ||
    row.authMethod === "apple_srp_username_password" ||
    row.authMethod === "apple_rsa_srp_username_password"
  ) {
    if (row.username === null) {
      throw new Error("VNC username/password credential is missing a username");
    }
    return { ...common, authMethod: row.authMethod, username: row.username };
  }
  if (row.username !== null) {
    throw new Error("VNC password credential has an unexpected username");
  }
  return { ...common, authMethod: row.authMethod };
}

function credentialHostLabels(
  hosts: readonly { readonly id: string; readonly displayName: string }[],
) {
  return hosts.map(({ id, displayName }) => {
    return { id, displayName };
  });
}
function credentialAudit(
  action: "credential.created" | "credential.updated" | "credential.deleted",
) {
  return auditEventSql({
    orgId: vncCredentials.orgId,
    userId: vncCredentials.userId,
    type: "remote_device",
    action,
    connectionKind: "vnc",
    details: auditDetailsSql({
      credentialId: vncCredentials.id,
      displayName: vncCredentials.name,
    }),
  }).as("audit_event_id");
}
export const listVncCredentials$ = command(
  async (
    { set },
    owner: VncOwner,
    signal: AbortSignal,
  ): Promise<VncCredentialResponse[]> => {
    const db = set(writeDb$);
    const rows = await db
      .select({
        credential: vncCredentialMetadata,
        host: {
          id: vncConnections.id,
          displayName: vncConnections.displayName,
        },
      })
      .from(vncCredentials)
      .leftJoin(
        vncConnections,
        and(
          eq(vncConnections.credentialId, vncCredentials.id),
          eq(vncConnections.orgId, vncCredentials.orgId),
          eq(vncConnections.userId, vncCredentials.userId),
        ),
      )
      .where(
        and(
          eq(vncCredentials.orgId, owner.orgId),
          eq(vncCredentials.userId, owner.userId),
        ),
      )
      .orderBy(
        asc(vncCredentials.createdAt),
        asc(vncCredentials.id),
        asc(vncConnections.id),
      );
    signal.throwIfAborted();
    const values = new Map<string, VncCredentialResponse>();
    for (const row of rows) {
      let value = values.get(row.credential.id);
      if (!value) {
        value = response(row.credential, []);
        values.set(value.id, value);
      }
      if (row.host) {
        value.hosts.push(row.host);
      }
    }
    return [...values.values()];
  },
);

export function validVncClientAuthentication(
  authentication: VncAuthentication,
): boolean {
  if (isVncKerberosMethod(authentication.method)) {
    const parsed = safeSync(() => {
      if (!isVncKerberosMethod(authentication.method)) {
        throw new Error("Invalid Kerberos credential");
      }
      return canonicalizeVncKerberos(authentication);
    });
    return "ok" in parsed;
  }
  if (
    authentication.method !== "client_certificate" &&
    authentication.method !== "client_certificate_vnc_password"
  ) {
    return true;
  }
  const result = safeSync(() => {
    return parseVncClientIdentity(
      authentication.certificateChain,
      authentication.privateKey,
    );
  });
  return "ok" in result;
}

async function encryptAuthentication(
  authentication: VncAuthentication,
  featureContext: FeatureSwitchContext,
) {
  if (
    authentication.method === "qemu_kerberos_ticket" ||
    authentication.method === "qemu_kerberos_keytab" ||
    authentication.method === "qemu_kerberos_password"
  ) {
    const canonical = canonicalizeVncKerberos(authentication);
    return {
      authMethod: authentication.method,
      username: null,
      encryptedPassword: null,
      encryptedClientIdentity: null,
      encryptedKerberosCredential: await encryptStoredSecretValue(
        JSON.stringify(canonical.authentication),
        featureContext,
      ),
      kerberosInitiator: canonical.authentication.initiator,
      kerberosService:
        canonical.authentication.method === "qemu_kerberos_ticket"
          ? canonical.authentication.service
          : null,
      kerberosDeclaredExpiresAt: canonical.declaredExpiresAt,
    };
  }
  const identity =
    authentication.method === "client_certificate" ||
    authentication.method === "client_certificate_vnc_password"
      ? parseVncClientIdentity(
          authentication.certificateChain,
          authentication.privateKey,
        )
      : null;
  return {
    authMethod: authentication.method,
    encryptedKerberosCredential: null,
    kerberosInitiator: null,
    kerberosService: null,
    kerberosDeclaredExpiresAt: null,
    username:
      authentication.method === "username_password" ||
      authentication.method === "qemu_scram_sha256" ||
      authentication.method === "rsa_aes_username_password" ||
      authentication.method === "apple_dh_username_password" ||
      authentication.method === "apple_srp_username_password" ||
      authentication.method === "apple_rsa_srp_username_password"
        ? authentication.username
        : null,
    encryptedPassword:
      authentication.method === "client_certificate"
        ? null
        : await encryptStoredSecretValue(
            authentication.password,
            featureContext,
          ),
    encryptedClientIdentity:
      identity === null
        ? null
        : await encryptStoredSecretValue(
            JSON.stringify(identity),
            featureContext,
          ),
  };
}

async function prepareCredential(
  body: CreateVncCredentialRequest,
  featureContext: FeatureSwitchContext,
) {
  return {
    name: body.name,
    ...(await encryptAuthentication(body.authentication, featureContext)),
  };
}

export async function prepareVncCredentialSelection(
  selection: VncCredentialSelection,
  featureContext: FeatureSwitchContext,
) {
  return "id" in selection
    ? { id: selection.id }
    : { create: await prepareCredential(selection.create, featureContext) };
}

function isCredentialReferenceViolation(error: unknown): boolean {
  if (!(error instanceof Error)) {
    return false;
  }
  const { cause } = error;
  const code = safeSqlStateCode(error);
  return (
    (code === "23503" || code === "23001") &&
    typeof cause === "object" &&
    cause !== null &&
    "constraint" in cause &&
    (cause.constraint === "vnc_connections_credential_owner_fk" ||
      cause.constraint === "vnc_connections_credential_profile_fk")
  );
}

export const createVncCredential$ = command(
  async (
    { set },
    args: {
      readonly owner: VncOwner;
      readonly body: CreateVncCredentialRequest;
      readonly id: string;
      readonly featureContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<VncResult<VncCredentialResponse | undefined>> => {
    const db = set(writeDb$);
    const preflight = await set(
      inspectVncCreationId$,
      args.owner,
      "credential",
      args.id,
      signal,
    );
    signal.throwIfAborted();
    if (!preflight.ok) {
      return preflight;
    }
    if (!preflight.value) {
      return { ok: true, value: undefined };
    }
    if (!validVncClientAuthentication(args.body.authentication)) {
      return vncFailure(
        isVncKerberosMethod(args.body.authentication.method)
          ? "invalidKerberosCredential"
          : "invalidClientIdentity",
      );
    }
    const prepared = await prepareCredential(args.body, args.featureContext);
    signal.throwIfAborted();
    const inserted = await settle(
      db
        .insert(vncCredentials)
        .values({ ...args.owner, ...prepared, id: args.id })
        .returning({
          ...vncCredentialMetadata,
          auditEventId: credentialAudit("credential.created"),
        }),
      signal,
    );
    if (!inserted.ok) {
      return set(
        resolveVncCreationConflict$,
        {
          owner: args.owner,
          resource: "credential",
          id: args.id,
          error: inserted.error,
        },
        signal,
      );
    }
    const [created] = inserted.value;
    if (!created) {
      throw new Error("VNC credential insert returned no row");
    }
    return { ok: true, value: response(created, []) };
  },
);

function rejectCredentialUpdate(
  expectedRevision: number,
  authMethod: VncAuthentication["method"] | undefined,
  hosts: readonly {
    readonly generation: number;
    readonly securityType: typeof vncConnections.$inferSelect.securityType;
  }[],
): "profileMismatch" | "exhausted" | undefined {
  if (
    authMethod !== undefined &&
    hosts.some((host) => {
      return !isVncProfileCompatible(authMethod, host.securityType);
    })
  ) {
    return "profileMismatch";
  }
  if (
    expectedRevision === 2_147_483_647 ||
    (authMethod !== undefined &&
      hosts.some((host) => {
        return host.generation === 2_147_483_647;
      }))
  ) {
    return "exhausted";
  }
  return undefined;
}

function validKerberosRotation(
  initial: Metadata,
  authentication: VncAuthentication | undefined,
) {
  if (
    !authentication ||
    !isVncKerberosMethod(initial.authMethod) ||
    !isVncKerberosMethod(authentication.method)
  ) {
    return true;
  }
  const parsed = canonicalizeVncKerberos(authentication).authentication;
  return (
    initial.kerberosInitiator !== null &&
    sameKerberosPrincipal(parsed.initiator, initial.kerberosInitiator) &&
    (parsed.method !== "qemu_kerberos_ticket" ||
      (initial.kerberosService !== null &&
        sameKerberosPrincipal(parsed.service, initial.kerberosService)))
  );
}

function changesBoundKerberosSource(
  initial: Metadata,
  authentication: VncAuthentication | undefined,
  count: number,
) {
  return (
    count > 0 &&
    authentication !== undefined &&
    authentication.method !== initial.authMethod &&
    (isVncKerberosMethod(authentication.method) ||
      isVncKerberosMethod(initial.authMethod))
  );
}

export const updateVncCredential$ = command(
  async (
    { set },
    args: {
      readonly owner: VncOwner;
      readonly credentialId: string;
      readonly body: UpdateVncCredentialRequest;
      readonly featureContext: FeatureSwitchContext;
    },
    signal: AbortSignal,
  ): Promise<VncResult<VncCredentialResponse>> => {
    const db = set(writeDb$);
    const owner = args.owner;
    const [initial] = await db
      .select(vncCredentialMetadata)
      .from(vncCredentials)
      .where(ownedCredential(owner, args.credentialId));
    signal.throwIfAborted();
    if (!initial || initial.revision !== args.body.expectedRevision) {
      return vncFailure(initial ? "credentialConflict" : "credentialNotFound");
    }
    const authentication = args.body.authentication;
    if (authentication && !validVncClientAuthentication(authentication)) {
      return vncFailure(
        isVncKerberosMethod(authentication.method)
          ? "invalidKerberosCredential"
          : "invalidClientIdentity",
      );
    }
    if (!validKerberosRotation(initial, authentication)) {
      return vncFailure("profileMismatch");
    }
    const hosts = await db
      .select({
        id: vncConnections.id,
        displayName: vncConnections.displayName,
        generation: vncConnections.generation,
        securityType: vncConnections.securityType,
      })
      .from(vncConnections)
      .where(referencingConnections(owner, args.credentialId))
      .orderBy(asc(vncConnections.id));
    signal.throwIfAborted();
    if (changesBoundKerberosSource(initial, authentication, hosts.length)) {
      return vncFailure("profileMismatch");
    }
    const rejected = rejectCredentialUpdate(
      initial.revision,
      args.body.authentication?.method,
      hosts,
    );
    if (rejected) {
      return vncFailure(rejected);
    }
    const encrypted =
      authentication === undefined
        ? undefined
        : await encryptAuthentication(authentication, args.featureContext);
    signal.throwIfAborted();
    const invalidate = encrypted !== undefined && hosts.length > 0;
    // The profile FK pins each bound host to its credential's auth method.
    const updatedCredential = db.$with("updated_credential").as(
      db
        .update(vncCredentials)
        .set({
          name: args.body.name,
          ...encrypted,
          revision: sql`${vncCredentials.revision} + 1`,
          updatedAt: nowDate(),
        })
        .where(
          and(
            ownedCredential(owner, args.credentialId),
            eq(vncCredentials.revision, args.body.expectedRevision),
          ),
        )
        // Drizzle's CTE column proxy requires configurable selection fields.
        .returning({
          ...vncCredentialMetadata,
          auditEventId: credentialAudit("credential.updated"),
        }),
    );
    const rotatedHosts = db.$with("rotated_hosts").as(
      db
        .update(vncConnections)
        .set({
          generation: sql`${vncConnections.generation} + 1`,
          updatedAt: nowDate(),
        })
        .where(
          and(
            referencingConnections(owner, args.credentialId),
            // A zero-row credential write must not authorize host mutations.
            exists(db.select().from(updatedCredential)),
          ),
        )
        .returning({
          id: vncConnections.id,
          auditEventId: vncConnectionAuditSql("connection.updated"),
        }),
    );
    const written = await settle(
      db
        .with(updatedCredential, ...(invalidate ? [rotatedHosts] : []))
        .select()
        .from(updatedCredential),
      signal,
    );
    if (!written.ok) {
      if (isCredentialReferenceViolation(written.error)) {
        return vncFailure("profileMismatch");
      }
      throw written.error;
    }
    const [updated] = written.value;
    if (!updated) {
      const [remaining] = await db
        .select({ id: vncCredentials.id })
        .from(vncCredentials)
        .where(ownedCredential(owner, args.credentialId))
        .limit(1);
      signal.throwIfAborted();
      return vncFailure(
        remaining ? "credentialConflict" : "credentialNotFound",
      );
    }
    await set(notifyVncCredentialChange$, owner, args.credentialId, signal);
    return {
      ok: true,
      value: response(updated, credentialHostLabels(hosts)),
    };
  },
);

export const deleteVncCredential$ = command(
  async (
    { set },
    args: {
      readonly owner: VncOwner;
      readonly credentialId: string;
      readonly expectedRevision: number;
    },
    signal: AbortSignal,
  ): Promise<VncResult<undefined>> => {
    const db = set(writeDb$);
    // The RESTRICT credential FK rejects deleting a credential used by a host.
    const deleted = await settle(
      db
        .delete(vncCredentials)
        .where(
          and(
            ownedCredential(args.owner, args.credentialId),
            eq(vncCredentials.revision, args.expectedRevision),
          ),
        )
        .returning({
          id: vncCredentials.id,
          auditEventId: credentialAudit("credential.deleted"),
        }),
      signal,
    );
    if (!deleted.ok) {
      if (isCredentialReferenceViolation(deleted.error)) {
        return vncFailure("credentialInUse");
      }
      throw deleted.error;
    }
    if (deleted.value.length === 0) {
      const [remaining] = await db
        .select({ id: vncCredentials.id })
        .from(vncCredentials)
        .where(ownedCredential(args.owner, args.credentialId))
        .limit(1);
      signal.throwIfAborted();
      return vncFailure(
        remaining ? "credentialConflict" : "credentialNotFound",
      );
    }
    return { ok: true, value: undefined };
  },
);
