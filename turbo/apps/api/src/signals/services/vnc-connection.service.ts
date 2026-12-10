import { vncConnectionAuditSql } from "./audit-event-sql";
import { publishRemoteConnectionDevice } from "./remote-device-publication";
import {
  vncConnectionResponseSchema,
  type CreateVncConnectionRequest,
  type UpdateVncConnectionRequest,
  type VncConnectionResponse,
} from "@okouai/api-contracts/contracts/vnc-connections";
import {
  isFeatureEnabled,
  type FeatureSwitchContext,
} from "@okouai/core/feature-switch";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { sshConnections } from "@okouai/db/runtime/ssh-connection";
import { vncConnections } from "@okouai/db/schema/vnc-connection";
import { vncCredentials } from "@okouai/db/schema/vnc-credential";
import { and, asc, count, eq, sql, type SQL } from "drizzle-orm";
import {
  QueryBuilder,
  type PgUpdateSetSource,
  type WithSubqueryWithSelection,
} from "drizzle-orm/pg-core";
import { isForeignKeyViolation, safeSqlStateCode } from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { pgTextDecoder } from "../../lib/db-structured-result";
import { command } from "ccstate";
import { writeDb$ } from "../external/db";
import { publishRemoteDevicesChangedSafely } from "../external/realtime";
import { bestEffort, settle } from "../utils";
import { publishCloudflareAccessClientInvalidation } from "./cloudflare-access-client-invalidation.service";
import { publishTailscaleClientInvalidation } from "./tailscale-client-invalidation.service";
import {
  canonicalizeVncHost,
  isVncProfileCompatible,
  prepareVncSecurity,
  prepareVncTransport,
  validateVncProfileRoute,
  vncFailure,
  type VncResult,
} from "./vnc-configuration.utils";
import {
  inspectVncCreationId$,
  resolveVncCreationConflict$,
} from "./vnc-creation.service";
import {
  prepareVncCredentialSelection,
  validVncClientAuthentication,
} from "./vnc-credential.service";
import type { VncOwner } from "./vnc-owner-lifecycle.service";
import {
  validateVncNetworkReferences$,
  vncNetworkPublication,
} from "./vnc-network-publication";
import {
  storedVncSecurity,
  storedVncTransportMetadata,
} from "./vnc-stored-route";
import { vncCreationTimestamp } from "./remote-connection-creation-timestamp.utils";
import { publishRemoteRunnerInvalidation$ } from "./remote-runtime-wakeup.service";
import {
  isVncKerberosMethod,
  sameKerberosPrincipal,
  vncKerberosAuthenticationSchema,
} from "@okouai/api-contracts/contracts/vnc-kerberos";

const notifyVncConnectionChange$ = command(
  async (
    { set },
    args: { readonly owner: VncOwner; readonly connectionId: string },
    signal: AbortSignal,
  ) => {
    await set(
      publishRemoteRunnerInvalidation$,
      { ...args.owner, connectionId: args.connectionId },
      "vnc",
    );
    signal.throwIfAborted();
    await publishVncNetworkReferenceChange(args.owner);
    signal.throwIfAborted();
    await publishRemoteDevicesChangedSafely(args.owner);
    signal.throwIfAborted();
  },
);

/** Owner-scoped reference metadata contains no other member's Host details. */
export async function publishVncNetworkReferenceChange(owner: VncOwner) {
  await Promise.all([
    bestEffort(publishCloudflareAccessClientInvalidation(owner)),
    bestEffort(publishTailscaleClientInvalidation(owner)),
  ]);
}

const vncCredentialMetadata = Object.freeze({
  id: vncCredentials.id,
  name: vncCredentials.name,
  username: vncCredentials.username,
  authMethod: vncCredentials.authMethod,
  kerberosInitiator: vncCredentials.kerberosInitiator,
  kerberosService: vncCredentials.kerberosService,
  revision: vncCredentials.revision,
  createdAt: vncCredentials.createdAt,
  updatedAt: vncCredentials.updatedAt,
});

const metadata = Object.freeze({
  id: vncConnections.id,
  displayName: vncConnections.displayName,
  host: vncConnections.host,
  port: vncConnections.port,
  transportType: vncConnections.transportType,
  sshConnectionId: vncConnections.sshConnectionId,
  cloudflareAccessId: vncConnections.cloudflareAccessId,
  tailscaleId: vncConnections.tailscaleId,
  originTlsServerName: vncConnections.originTlsServerName,
  originTlsTrustMode: vncConnections.originTlsTrustMode,
  originTlsCaBundle: vncConnections.originTlsCaBundle,
  kdcCloudflareAccessId: vncConnections.kdcCloudflareAccessId,
  kdcTailscaleId: vncConnections.kdcTailscaleId,
  x509ServerName: vncConnections.x509ServerName,
  credentialId: vncConnections.credentialId,
  authMethod: vncConnections.authMethod,
  securityType: vncConnections.securityType,
  trustMode: vncConnections.trustMode,
  caBundle: vncConnections.caBundle,
  rsaServerKeySha256: vncConnections.rsaServerKeySha256,
  kerberosService: vncConnections.kerberosService,
  kdcHost: vncConnections.kdcHost,
  kdcPort: vncConnections.kdcPort,
  kdcTransportType: vncConnections.kdcTransportType,
  kdcSshConnectionId: vncConnections.kdcSshConnectionId,
  kerberosTicketLifetimeSeconds: vncConnections.kerberosTicketLifetimeSeconds,
  kerberosRenewableLifetimeSeconds:
    vncConnections.kerberosRenewableLifetimeSeconds,
  generation: vncConnections.generation,
  createdAt: vncCreationTimestamp.as("vnc_created_at"),
  updatedAt: vncConnections.updatedAt,
});
const vncCreationSelection = Object.freeze({
  ...metadata,
  remoteDeviceId: vncConnections.remoteDeviceId,
  orgId: vncConnections.orgId,
  userId: vncConnections.userId,
});
type Metadata = Omit<
  Pick<typeof vncConnections.$inferSelect, keyof typeof metadata>,
  "createdAt"
> & { readonly createdAt: string };
type CredentialMetadata = Pick<
  typeof vncCredentials.$inferSelect,
  keyof typeof vncCredentialMetadata
>;

function ownedConnections(owner: VncOwner) {
  return and(
    eq(vncConnections.orgId, owner.orgId),
    eq(vncConnections.userId, owner.userId),
  );
}

function ownedConnection(owner: VncOwner, connectionId: string) {
  return and(ownedConnections(owner), eq(vncConnections.id, connectionId));
}

function response(
  row: Metadata,
  credential: { readonly name: string } | null,
): VncConnectionResponse {
  const transport = storedVncTransportMetadata(row);
  if (!isVncProfileCompatible(row.authMethod, row.securityType)) {
    throw new Error("VNC connection has an invalid stored profile");
  }
  const credentialless = row.authMethod === "none";
  if (credentialless !== (row.credentialId === null && credential === null)) {
    throw new Error(
      "VNC connection has an invalid stored credential reference",
    );
  }
  return vncConnectionResponseSchema.parse({
    ...(transport.type === "direct" ? {} : { transport }),
    ...(row.authMethod === "rsa_aes_password" ||
    row.authMethod === "rsa_aes_username_password"
      ? { rsaAesAuthentication: row.authMethod }
      : {}),
    ...(isVncKerberosMethod(row.authMethod)
      ? { kerberosAuthentication: row.authMethod }
      : {}),
    id: row.id,
    displayName: row.displayName,
    host: row.host,
    port: row.port,
    ...(credentialless
      ? { credential: { type: "none" } }
      : {
          credentialId: row.credentialId,
          credentialName: credential?.name,
          ...(row.authMethod === "client_certificate" ||
          row.authMethod === "client_certificate_vnc_password"
            ? { clientCertificateAuthentication: row.authMethod }
            : {}),
        }),
    security: storedVncSecurity(row),
    generation: row.generation,
    createdAt: row.createdAt,
    updatedAt: row.updatedAt.toISOString(),
  });
}

export const listVncConnections$ = command(
  async (
    { set },
    owner: VncOwner,
    signal: AbortSignal,
  ): Promise<VncConnectionResponse[]> => {
    const db = set(writeDb$);
    const rows = await db
      .select({
        connection: metadata,
        credential: { name: vncCredentials.name },
      })
      .from(vncConnections)
      .leftJoin(
        vncCredentials,
        and(
          eq(vncCredentials.id, vncConnections.credentialId),
          eq(vncCredentials.orgId, vncConnections.orgId),
          eq(vncCredentials.userId, vncConnections.userId),
        ),
      )
      .where(ownedConnections(owner))
      .orderBy(asc(vncConnections.createdAt), asc(vncConnections.id));
    signal.throwIfAborted();
    return rows.map(({ connection, credential }) => {
      return response(connection, credential);
    });
  },
);

export const summarizeVncConnections$ = command(
  async (
    { set },
    owner: VncOwner,
    signal: AbortSignal,
  ): Promise<{ readonly configuredCount: number }> => {
    const db = set(writeDb$);
    const [row] = await db
      .select({ configuredCount: count() })
      .from(vncConnections)
      .where(ownedConnections(owner));
    signal.throwIfAborted();
    if (!row) {
      throw new Error("VNC connection count query returned no row");
    }
    return row;
  },
);

function validCreateCredentialProfile(
  credential: CreateVncConnectionRequest["credential"],
  securityType: Metadata["securityType"],
): boolean {
  if ("type" in credential) {
    return securityType === "x509_none";
  }
  return (
    !("create" in credential) ||
    isVncProfileCompatible(
      credential.create.authentication.method,
      securityType,
    )
  );
}

function validSelectedCredentialProfile(
  credential: Pick<
    CredentialMetadata,
    "authMethod" | "kerberosInitiator" | "kerberosService"
  > | null,
  security: Pick<Metadata, "securityType" | "kerberosService" | "kdcHost">,
): boolean {
  if (credential === null) {
    return security.securityType === "x509_none";
  }
  if (!isVncProfileCompatible(credential.authMethod, security.securityType)) {
    return false;
  }
  if (!isVncKerberosMethod(credential.authMethod)) {
    return true;
  }
  if (
    credential.kerberosInitiator === null ||
    security.kerberosService === null ||
    credential.kerberosInitiator.realm !== security.kerberosService.realm
  ) {
    return false;
  }
  return credential.authMethod === "qemu_kerberos_ticket"
    ? security.kdcHost === null &&
        credential.kerberosService !== null &&
        sameKerberosPrincipal(
          credential.kerberosService,
          security.kerberosService,
        )
    : security.kdcHost !== null;
}

function validInlineKerberosProfile(
  authentication: unknown,
  security: Pick<Metadata, "securityType" | "kerberosService" | "kdcHost">,
) {
  const parsed = vncKerberosAuthenticationSchema.safeParse(authentication);
  if (!parsed.success) {
    return false;
  }
  return validSelectedCredentialProfile(
    {
      authMethod: parsed.data.method,
      kerberosInitiator: parsed.data.initiator,
      kerberosService:
        parsed.data.method === "qemu_kerberos_ticket"
          ? parsed.data.service
          : null,
    },
    security,
  );
}

function invalidInlineCredential(
  credential: CreateVncConnectionRequest["credential"] | undefined,
  security: Pick<Metadata, "securityType" | "kerberosService" | "kdcHost">,
) {
  if (!credential || !("create" in credential)) {
    return undefined;
  }
  const authentication = credential.create.authentication;
  if (!isVncProfileCompatible(authentication.method, security.securityType)) {
    return "profileMismatch" as const;
  }
  if (!validVncClientAuthentication(authentication)) {
    return isVncKerberosMethod(authentication.method)
      ? ("invalidKerberosCredential" as const)
      : ("invalidClientIdentity" as const);
  }
  if (
    isVncKerberosMethod(authentication.method) &&
    !validInlineKerberosProfile(authentication, security)
  ) {
    return "profileMismatch" as const;
  }
  return undefined;
}

function credentialDatabaseValues(credential: CredentialMetadata | null) {
  return {
    credentialId: credential?.id ?? null,
    authMethod: credential?.authMethod ?? ("none" as const),
  };
}

function validUpdatedCredentialProfile(
  currentCredentialId: string | null,
  credential: UpdateVncConnectionRequest["credential"],
  securityType: Metadata["securityType"],
) {
  if (credential !== undefined && "type" in credential) {
    return securityType === "x509_none";
  }
  return (
    credential !== undefined ||
    currentCredentialId !== null ||
    securityType === "x509_none"
  );
}

function ownedSshConnection(owner: VncOwner, sshConnectionId: string) {
  return and(
    eq(sshConnections.id, sshConnectionId),
    eq(sshConnections.orgId, owner.orgId),
    eq(sshConnections.userId, owner.userId),
  );
}

function ownedCredential(owner: VncOwner, credentialId: string) {
  return and(
    eq(vncCredentials.id, credentialId),
    eq(vncCredentials.orgId, owner.orgId),
    eq(vncCredentials.userId, owner.userId),
  );
}

interface CreateVncConnectionArgs {
  readonly owner: VncOwner;
  readonly body: CreateVncConnectionRequest;
  readonly featureContext: FeatureSwitchContext;
}

const createdVncConnectionCteName = "created_vnc_connection";

// Sessionless fragments: the owning command constructs the parent INSERT and
// executes the compound statement. No database handle leaves that command.
function inlineVncCredentialCtes(
  owner: VncOwner,
  create: NonNullable<
    Awaited<ReturnType<typeof prepareVncCredentialSelection>>["create"]
  >,
) {
  const qb = new QueryBuilder();
  const parent = sql.identifier(createdVncConnectionCteName);
  const credentialId = sql`${parent}.${sql.identifier(vncConnections.credentialId.name)}`;
  // The same generator as the credential's physical UUID default. A
  // no-FROM SELECT has no complete builder in installed Drizzle.
  const generated = qb
    .$with("new_vnc_credential_id", { id: vncCredentials.id })
    .as(sql`select gen_random_uuid() as id`);
  // Drizzle INSERT SELECT requires every schema column. This partial
  // column list retains the database revision/timestamp defaults and
  // gates the child on actual parent RETURNING, including zero rows.
  const createdCredential = qb.$with("created_vnc_credential", {
    ...vncCredentialMetadata,
  }).as(sql`
      insert into ${vncCredentials}
        (id, org_id, user_id, name, username, auth_method,
         encrypted_password, encrypted_client_identity, encrypted_kerberos_credential,
         kerberos_initiator, kerberos_service, kerberos_declared_expires_at)
      select ${credentialId},
        ${sql.param(owner.orgId, vncCredentials.orgId)},
        ${sql.param(owner.userId, vncCredentials.userId)},
        ${sql.param(create.name, vncCredentials.name)},
        ${sql.param(create.username, vncCredentials.username)},
        ${sql.param(create.authMethod, vncCredentials.authMethod)},
        ${sql.param(create.encryptedPassword, vncCredentials.encryptedPassword)},
        ${sql.param(create.encryptedClientIdentity, vncCredentials.encryptedClientIdentity)},
        ${sql.param(create.encryptedKerberosCredential, vncCredentials.encryptedKerberosCredential)},
        ${sql.param(create.kerberosInitiator, vncCredentials.kerberosInitiator)},
        ${sql.param(create.kerberosService, vncCredentials.kerberosService)},
        ${sql.param(create.kerberosDeclaredExpiresAt, vncCredentials.kerberosDeclaredExpiresAt)}
      from ${parent}
      returning id, name, username, auth_method, kerberos_initiator, kerberos_service,
        revision, created_at, updated_at
    `);
  const exhausted = qb
    .select({ count: count().as("count") })
    .from(createdCredential)
    .as("exhausted_vnc_credential");
  return { generated, createdCredential, exhausted };
}

const prepareCreateVncConnection$ = command(
  async ({ set }, args: CreateVncConnectionArgs, signal: AbortSignal) => {
    const preflight = await set(
      inspectVncCreationId$,
      args.owner,
      "connection",
      args.body.id,
      signal,
    );
    signal.throwIfAborted();
    if (!preflight.ok) {
      return preflight;
    }
    if (!preflight.value) {
      return { ok: true as const, value: undefined };
    }
    const host = canonicalizeVncHost(args.body.host);
    if (!host.ok) {
      return host;
    }
    const security = prepareVncSecurity(args.body.security);
    if (!security.ok) {
      return security;
    }
    const transport = prepareVncTransport(
      args.body.transport,
      host.value,
      args.body.port,
    );
    if (!transport.ok) {
      return transport;
    }
    const route = validateVncProfileRoute(
      security.value.securityType,
      host.value,
      transport.value.transportType,
      transport.value.originTlsServerName,
      security.value.x509ServerName,
    );
    if (!route.ok) {
      return route;
    }
    if (
      !validCreateCredentialProfile(
        args.body.credential,
        security.value.securityType,
      )
    ) {
      return vncFailure("profileMismatch");
    }
    const invalidCredential = invalidInlineCredential(
      args.body.credential,
      security.value,
    );
    if (invalidCredential) {
      return vncFailure(invalidCredential);
    }
    if (
      !(await set(
        validateVncNetworkReferences$,
        args.owner,
        {
          ...transport.value,
          ...security.value,
        },
        signal,
      ))
    ) {
      return vncFailure("networkConfigUnavailable");
    }
    if (security.value.kdcSshConnectionId !== null) {
      const [ssh] = await set(writeDb$)
        .select({ id: sshConnections.id })
        .from(sshConnections)
        .where(
          ownedSshConnection(args.owner, security.value.kdcSshConnectionId),
        );
      signal.throwIfAborted();
      if (!ssh) {
        return vncFailure("sshConnectionNotFound");
      }
    }
    const preparedCredential =
      "type" in args.body.credential
        ? null
        : await prepareVncCredentialSelection(
            args.body.credential,
            args.featureContext,
          );
    signal.throwIfAborted();
    return {
      ok: true as const,
      value: { host, security, transport, preparedCredential },
    };
  },
);

type PreparedVncCreate = NonNullable<
  Extract<
    Awaited<ReturnType<typeof prepareCreateVncConnection$.write>>,
    { readonly ok: true }
  >["value"]
>;

function vncConnectionCreationValues(
  args: CreateVncConnectionArgs,
  prepared: PreparedVncCreate,
) {
  return {
    ...args.owner,
    id: args.body.id,
    remoteDeviceId: args.body.remoteDeviceId ?? sql`gen_random_uuid()`,
    displayName: args.body.displayName,
    host: prepared.host.value,
    port: args.body.port,
    ...prepared.transport.value,
    ...prepared.security.value,
  };
}

const writeInlineVncConnectionCreate$ = command(
  async (
    { set },
    args: CreateVncConnectionArgs,
    prepared: PreparedVncCreate,
    create: Parameters<typeof inlineVncCredentialCtes>[1],
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const publication = vncNetworkPublication(args.owner, {
      ...prepared.security.value,
      ...prepared.transport.value,
    });
    const { generated, createdCredential, exhausted } = inlineVncCredentialCtes(
      args.owner,
      create,
    );
    const connection = db.$with(createdVncConnectionCteName).as(
      db
        .insert(vncConnections)
        .values({
          ...vncConnectionCreationValues(args, prepared),
          credentialId: sql`(select ${generated.id} from ${generated})`,
          authMethod: create.authMethod,
        })
        .returning({
          ...vncCreationSelection,
          auditEventId: vncConnectionAuditSql("connection.created"),
        }),
    );
    const devices =
      args.body.remoteDeviceId === undefined
        ? [publishRemoteConnectionDevice(db, connection, args.body.displayName)]
        : [];
    const complete = publication.completion(connection);
    const [created] = await db
      .with(
        ...publication.ctes,
        generated,
        connection,
        ...devices,
        createdCredential,
        complete,
      )
      .select()
      .from(complete)
      .crossJoin(exhausted)
      .leftJoin(connection, sql`true`)
      .leftJoin(createdCredential, sql`true`);
    signal.throwIfAborted();
    if (!created?.created_vnc_connection || !created.created_vnc_credential) {
      throw new Error("VNC connection insert returned no row");
    }
    return {
      ok: true as const,
      value: response(
        created.created_vnc_connection,
        created.created_vnc_credential,
      ),
    };
  },
);

const writeVncConnectionCreate$ = command(
  async (
    { set },
    args: CreateVncConnectionArgs,
    prepared: PreparedVncCreate,
    credentialId: string | undefined,
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const credential =
      credentialId === undefined
        ? null
        : (
            await db
              .select(vncCredentialMetadata)
              .from(vncCredentials)
              .where(ownedCredential(args.owner, credentialId))
          )[0];
    signal.throwIfAborted();
    if (credential === undefined) {
      return vncFailure("credentialNotFound");
    }
    if (!validSelectedCredentialProfile(credential, prepared.security.value)) {
      return vncFailure("profileMismatch");
    }
    const publication = vncNetworkPublication(args.owner, {
      ...prepared.security.value,
      ...prepared.transport.value,
    });
    const connection = db.$with(createdVncConnectionCteName).as(
      db
        .insert(vncConnections)
        .values({
          ...vncConnectionCreationValues(args, prepared),
          ...credentialDatabaseValues(credential),
        })
        .returning({
          ...vncCreationSelection,
          auditEventId: vncConnectionAuditSql("connection.created"),
        }),
    );
    const devices =
      args.body.remoteDeviceId === undefined
        ? [publishRemoteConnectionDevice(db, connection, args.body.displayName)]
        : [];
    const complete = publication.completion(connection);
    const [created] = await db
      .with(...publication.ctes, connection, ...devices, complete)
      .select()
      .from(complete)
      .leftJoin(connection, sql`true`);
    signal.throwIfAborted();
    if (!created?.created_vnc_connection) {
      throw new Error("VNC connection insert returned no row");
    }
    return {
      ok: true as const,
      value: response(created.created_vnc_connection, credential),
    };
  },
);

export const createVncConnection$ = command(
  async (
    { set },
    args: CreateVncConnectionArgs,
    signal: AbortSignal,
  ): Promise<VncResult<VncConnectionResponse | undefined>> => {
    if (
      args.body.remoteDeviceId !== undefined &&
      !isFeatureEnabled(FeatureSwitchKey.RemoteDevices, args.featureContext)
    ) {
      return vncFailure("remoteDeviceNotFound");
    }
    const db = set(writeDb$);
    const prepared = await set(prepareCreateVncConnection$, args, signal);
    signal.throwIfAborted();
    if (!prepared.ok || prepared.value === undefined) {
      return prepared;
    }
    const { security, transport, preparedCredential } = prepared.value;
    const written = await settle(
      (async () => {
        const owner = args.owner;
        const [existing] = await db
          .select({
            orgId: vncConnections.orgId,
            userId: vncConnections.userId,
          })
          .from(vncConnections)
          .where(eq(vncConnections.id, args.body.id));
        signal.throwIfAborted();
        if (existing) {
          return existing.orgId === owner.orgId &&
            existing.userId === owner.userId
            ? { ok: true as const, value: undefined }
            : vncFailure("resourceIdConflict");
        }
        if (transport.value.sshConnectionId !== null) {
          const [ssh] = await db
            .select({ id: sshConnections.id })
            .from(sshConnections)
            .where(ownedSshConnection(owner, transport.value.sshConnectionId));
          signal.throwIfAborted();
          if (ssh === undefined) {
            return vncFailure("sshConnectionNotFound");
          }
        }
        if (preparedCredential?.create !== undefined) {
          const create = preparedCredential.create;
          if (
            !isVncProfileCompatible(
              create.authMethod,
              security.value.securityType,
            )
          ) {
            return vncFailure("profileMismatch");
          }
          return set(
            writeInlineVncConnectionCreate$,
            args,
            prepared.value,
            create,
            signal,
          );
        }
        return set(
          writeVncConnectionCreate$,
          args,
          prepared.value,
          preparedCredential?.id,
          signal,
        );
      })(),
    );
    signal.throwIfAborted();
    if (!written.ok) {
      if (
        isForeignKeyViolation(
          written.error,
          "vnc_connections_remote_device_owner_fk",
        )
      ) {
        return vncFailure("remoteDeviceNotFound");
      }
      if (safeSqlStateCode(written.error) === "40P01") {
        return vncFailure("generationConflict");
      }
      if (safeSqlStateCode(written.error) === "22012") {
        return vncFailure("networkConfigUnavailable");
      }
      const reference = referenceViolation(written.error);
      if (reference) {
        return vncFailure(reference);
      }
      return set(
        resolveVncCreationConflict$,
        {
          owner: args.owner,
          resource: "connection",
          id: args.body.id,
          error: written.error,
        },
        signal,
      );
    }
    if (written.value.ok && written.value.value !== undefined) {
      await Promise.all([
        publishVncNetworkReferenceChange(args.owner),
        publishRemoteDevicesChangedSafely(args.owner),
      ]);
    }
    return written.value;
  },
);

interface UpdateVncConnectionArgs {
  readonly owner: VncOwner;
  readonly connectionId: string;
  readonly body: UpdateVncConnectionRequest;
  readonly featureContext: FeatureSwitchContext;
}

interface PreparedVncUpdate {
  readonly host: ReturnType<typeof canonicalizeVncHost> | undefined;
  readonly security:
    Extract<ReturnType<typeof prepareVncSecurity>, { ok: true }> | undefined;
  readonly preparedCredential:
    Awaited<ReturnType<typeof prepareVncCredentialSelection>> | undefined;
}

const prepareUpdateVncConnection$ = command(
  async ({ set }, args: UpdateVncConnectionArgs, signal: AbortSignal) => {
    const db = set(writeDb$);
    const host =
      args.body.host === undefined
        ? undefined
        : canonicalizeVncHost(args.body.host);
    if (host !== undefined && !host.ok) {
      return host;
    }
    const security =
      args.body.security === undefined
        ? undefined
        : prepareVncSecurity(args.body.security);
    if (security !== undefined && !security.ok) {
      return security;
    }
    const [initial] = await db
      .select(metadata)
      .from(vncConnections)
      .where(ownedConnection(args.owner, args.connectionId));
    signal.throwIfAborted();
    if (!initial) {
      return vncFailure("connectionNotFound");
    }
    if (initial.generation !== args.body.expectedGeneration) {
      return vncFailure("generationConflict");
    }
    const prospective = resolveVncConnectionUpdate(
      initial,
      args,
      host,
      security,
      undefined,
    );
    if (!prospective.ok) {
      return prospective;
    }
    const invalidCredential = invalidInlineCredential(
      args.body.credential,
      security?.value ?? initial,
    );
    if (invalidCredential) {
      return vncFailure(invalidCredential);
    }
    const selectedSecurity = security?.value ?? initial;
    if (
      !(await set(
        validateVncNetworkReferences$,
        args.owner,
        {
          ...selectedSecurity,
          ...prospective.value.transport.value,
        },
        signal,
      ))
    ) {
      return vncFailure("networkConfigUnavailable");
    }
    if (selectedSecurity.kdcSshConnectionId !== null) {
      const [ssh] = await db
        .select({ id: sshConnections.id })
        .from(sshConnections)
        .where(
          ownedSshConnection(args.owner, selectedSecurity.kdcSshConnectionId),
        );
      signal.throwIfAborted();
      if (!ssh) {
        return vncFailure("sshConnectionNotFound");
      }
    }
    const preparedCredential =
      args.body.credential === undefined || "type" in args.body.credential
        ? undefined
        : await prepareVncCredentialSelection(
            args.body.credential,
            args.featureContext,
          );
    signal.throwIfAborted();
    return { ok: true as const, value: { host, security, preparedCredential } };
  },
);

function resolveVncConnectionUpdate(
  current: Metadata,
  args: UpdateVncConnectionArgs,
  host: ReturnType<typeof canonicalizeVncHost> | undefined,
  security: ReturnType<typeof prepareVncSecurity> | undefined,
  preparedCredential:
    Awaited<ReturnType<typeof prepareVncCredentialSelection>> | undefined,
) {
  const newHost = (host?.ok ? host.value : undefined) ?? current.host;
  const newPort = args.body.port ?? current.port;
  const requestedTransport =
    args.body.transport ?? storedVncTransportMetadata(current);
  if ("needsRebind" in requestedTransport) {
    return vncFailure("rebindRequired");
  }
  const transport = prepareVncTransport(requestedTransport, newHost, newPort);
  if (!transport.ok) {
    return transport;
  }
  const securityType =
    (security?.ok ? security.value : undefined)?.securityType ??
    current.securityType;
  const route = validateVncProfileRoute(
    securityType,
    newHost,
    transport.value.transportType,
    transport.value.originTlsServerName,
    security?.ok ? security.value.x509ServerName : current.x509ServerName,
  );
  if (!route.ok) {
    return route;
  }
  if (
    !validUpdatedCredentialProfile(
      current.credentialId,
      args.body.credential,
      securityType,
    )
  ) {
    return vncFailure("profileMismatch");
  }
  if (
    preparedCredential?.create !== undefined &&
    !isVncProfileCompatible(preparedCredential.create.authMethod, securityType)
  ) {
    return vncFailure("profileMismatch");
  }
  return {
    ok: true as const,
    value: { newHost, newPort, transport, securityType },
  };
}

/** A parent removed after the plain reads is caught by its RESTRICT key. */
function referenceViolation(
  error: unknown,
):
  | "sshConnectionNotFound"
  | "credentialNotFound"
  | "profileMismatch"
  | "networkConfigUnavailable"
  | undefined {
  if (
    !isForeignKeyViolation(error) ||
    !(error instanceof Error) ||
    typeof error.cause !== "object" ||
    error.cause === null ||
    !("constraint" in error.cause)
  ) {
    return undefined;
  }
  switch (error.cause.constraint) {
    case "vnc_connections_cloudflare_org_fk":
    case "vnc_connections_tailscale_org_fk":
    case "vnc_connections_kdc_cloudflare_org_fk":
    case "vnc_connections_kdc_tailscale_org_fk": {
      return "networkConfigUnavailable";
    }
    case "vnc_connections_ssh_owner_fk": {
      return "sshConnectionNotFound";
    }
    case "vnc_connections_kdc_ssh_owner_fk": {
      return "sshConnectionNotFound";
    }
    case "vnc_connections_credential_owner_fk": {
      return "credentialNotFound";
    }
    case "vnc_connections_credential_profile_fk": {
      return "profileMismatch";
    }
    default: {
      return undefined;
    }
  }
}

function newVncCredentialIdQuery() {
  const builder = new QueryBuilder();
  // gen_random_uuid() is the credential id column's database default.
  return builder
    .$with("new_vnc_credential_id", { id: vncCredentials.id })
    .as(sql`SELECT gen_random_uuid() AS id`);
}

// Pure statement parts retain column decoders without carrying a DB executor.
function inlineVncCredentialParts(
  owner: VncOwner,
  create: NonNullable<
    Awaited<ReturnType<typeof prepareVncCredentialSelection>>["create"]
  >,
  updated: WithSubqueryWithSelection<typeof metadata, "updated_vnc_connection">,
) {
  const builder = new QueryBuilder();
  // INSERT SELECT in Drizzle 0.45 requires every column; this partial insert
  // preserves the schema-owned revision and timestamp defaults.
  const created = builder.$with("created_vnc_credential", {
    ...vncCredentialMetadata,
  }).as(sql`
    INSERT INTO ${vncCredentials} (
      ${sql.identifier(vncCredentials.id.name)},
      ${sql.identifier(vncCredentials.orgId.name)},
      ${sql.identifier(vncCredentials.userId.name)},
      ${sql.identifier(vncCredentials.name.name)},
      ${sql.identifier(vncCredentials.username.name)},
      ${sql.identifier(vncCredentials.authMethod.name)},
      ${sql.identifier(vncCredentials.encryptedPassword.name)},
      ${sql.identifier(vncCredentials.encryptedClientIdentity.name)},
      ${sql.identifier(vncCredentials.encryptedKerberosCredential.name)},
      ${sql.identifier(vncCredentials.kerberosInitiator.name)},
      ${sql.identifier(vncCredentials.kerberosService.name)},
      ${sql.identifier(vncCredentials.kerberosDeclaredExpiresAt.name)}
    )
    SELECT ${updated.credentialId}, ${owner.orgId}, ${owner.userId},
      ${create.name}, ${create.username}, ${create.authMethod},
      ${create.encryptedPassword}, ${create.encryptedClientIdentity},
      ${create.encryptedKerberosCredential},
      ${sql.param(create.kerberosInitiator, vncCredentials.kerberosInitiator)},
      ${sql.param(create.kerberosService, vncCredentials.kerberosService)},
      ${create.kerberosDeclaredExpiresAt}
    FROM ${updated}
    RETURNING ${sql.join(Object.values(vncCredentialMetadata), sql`, `)}
  `);
  const exhausted = builder
    .$with("exhausted_vnc_credential")
    .as(builder.select({ total: count().as("total") }).from(created));
  return {
    created,
    exhausted,
    metadata: {
      connection: {
        id: updated.id,
        displayName: updated.displayName,
        host: updated.host,
        port: updated.port,
        transportType: updated.transportType,
        sshConnectionId: updated.sshConnectionId,
        cloudflareAccessId: updated.cloudflareAccessId,
        tailscaleId: updated.tailscaleId,
        originTlsServerName: updated.originTlsServerName,
        originTlsTrustMode: updated.originTlsTrustMode,
        originTlsCaBundle: updated.originTlsCaBundle,
        kdcCloudflareAccessId: updated.kdcCloudflareAccessId,
        kdcTailscaleId: updated.kdcTailscaleId,
        x509ServerName: updated.x509ServerName,
        credentialId: updated.credentialId,
        authMethod: updated.authMethod,
        securityType: updated.securityType,
        trustMode: updated.trustMode,
        caBundle: updated.caBundle,
        rsaServerKeySha256: updated.rsaServerKeySha256,
        kerberosService: updated.kerberosService,
        kdcHost: updated.kdcHost,
        kdcPort: updated.kdcPort,
        kdcTransportType: updated.kdcTransportType,
        kdcSshConnectionId: updated.kdcSshConnectionId,
        kerberosTicketLifetimeSeconds: updated.kerberosTicketLifetimeSeconds,
        kerberosRenewableLifetimeSeconds:
          updated.kerberosRenewableLifetimeSeconds,
        generation: updated.generation,
        createdAt: updated.createdAt,
        updatedAt: updated.updatedAt,
      },
      credential: {
        id: created.id,
        name: created.name,
        username: created.username,
        authMethod: created.authMethod,
        kerberosInitiator: created.kerberosInitiator,
        kerberosService: created.kerberosService,
        revision: created.revision,
        createdAt: created.createdAt,
        updatedAt: created.updatedAt,
      },
    },
  };
}

function inlineVncConnectionResult(
  row:
    | {
        readonly connection: Metadata | null;
        readonly credential: CredentialMetadata | null;
      }
    | undefined,
): VncResult<VncConnectionResponse> {
  return row?.connection && row.credential
    ? { ok: true, value: response(row.connection, row.credential) }
    : vncFailure("generationConflict");
}

const writeInlineVncConnectionUpdate$ = command(
  async (
    { set },
    args: {
      readonly owner: VncOwner;
      readonly changes: PgUpdateSetSource<typeof vncConnections>;
      readonly expectedConnection: SQL | undefined;
      readonly create: Parameters<typeof inlineVncCredentialCtes>[1];
      readonly publication: ReturnType<typeof vncNetworkPublication>;
    },
    signal: AbortSignal,
  ) => {
    const db = set(writeDb$);
    const { owner, changes, expectedConnection, create, publication } = args;
    const newId = newVncCredentialIdQuery();
    const updated = db.$with("updated_vnc_connection").as(
      db
        .update(vncConnections)
        .set({
          ...changes,
          credentialId: newId.id,
          authMethod: create.authMethod,
          updatedAt: nowDate(),
        })
        .from(newId)
        .where(expectedConnection)
        .returning({
          ...metadata,
          auditEventId: vncConnectionAuditSql("connection.updated"),
        }),
    );
    const parts = inlineVncCredentialParts(owner, create, updated);
    const { created, exhausted } = parts;
    const complete = publication.completion(updated);
    const [written] = await db
      .with(...publication.ctes, newId, updated, created, exhausted, complete)
      .select({ ...parts.metadata, complete: complete.complete })
      .from(complete)
      .crossJoin(exhausted)
      .leftJoin(updated, sql`true`)
      .leftJoin(created, eq(created.id, updated.credentialId));
    signal.throwIfAborted();
    return inlineVncConnectionResult(written);
  },
);

const writeVncConnectionUpdate$ = command(
  async (
    { set },
    args: UpdateVncConnectionArgs,
    prepared: PreparedVncUpdate,
    signal: AbortSignal,
  ): Promise<VncResult<VncConnectionResponse>> => {
    const db = set(writeDb$);
    const { host, security, preparedCredential } = prepared;
    const owner = args.owner;
    const [current] = await db
      .select({
        ...metadata,
        version: sql`${vncConnections}.xmin::text`
          .mapWith(pgTextDecoder)
          .as("host_version"),
      })
      .from(vncConnections)
      .where(ownedConnection(owner, args.connectionId));
    signal.throwIfAborted();
    if (!current) {
      return vncFailure("connectionNotFound");
    }
    if (current.generation !== args.body.expectedGeneration) {
      return vncFailure("generationConflict");
    }
    if (current.generation === 2_147_483_647) {
      return vncFailure("exhausted");
    }
    const expectedConnection = and(
      ownedConnection(owner, args.connectionId),
      eq(vncConnections.generation, args.body.expectedGeneration),
      eq(sql`${vncConnections}.xmin::text`, current.version),
    );
    const resolved = resolveVncConnectionUpdate(
      current,
      args,
      host,
      security,
      preparedCredential,
    );
    if (!resolved.ok) {
      return resolved;
    }
    const { newHost, newPort, transport, securityType } = resolved.value;
    const selectedSecurity = security?.value ?? current;
    const publication = vncNetworkPublication(
      owner,
      { ...selectedSecurity, ...transport.value },
      current,
    );
    const changes = {
      displayName: args.body.displayName,
      host: newHost,
      port: newPort,
      ...transport.value,
      ...security?.value,
      generation: sql`${vncConnections.generation} + 1`,
    };
    if (transport.value.sshConnectionId !== null) {
      const [ssh] = await db
        .select({ id: sshConnections.id })
        .from(sshConnections)
        .where(ownedSshConnection(owner, transport.value.sshConnectionId));
      signal.throwIfAborted();
      if (ssh === undefined) {
        return vncFailure("sshConnectionNotFound");
      }
    }
    let credential: CredentialMetadata | undefined | null = null;
    if (preparedCredential?.create !== undefined) {
      return set(
        writeInlineVncConnectionUpdate$,
        {
          owner,
          changes,
          expectedConnection,
          create: preparedCredential.create,
          publication,
        },
        signal,
      );
    } else if (securityType !== "x509_none") {
      const credentialId = preparedCredential?.id ?? current.credentialId;
      if (credentialId === null) {
        return vncFailure("credentialNotFound");
      }
      [credential] = await db
        .select(vncCredentialMetadata)
        .from(vncCredentials)
        .where(ownedCredential(owner, credentialId));
      signal.throwIfAborted();
    }
    if (credential === undefined) {
      return vncFailure("credentialNotFound");
    }
    if (!validSelectedCredentialProfile(credential, selectedSecurity)) {
      return vncFailure("profileMismatch");
    }
    const changed = db.$with("updated_vnc_connection").as(
      db
        .update(vncConnections)
        .set({
          ...changes,
          ...credentialDatabaseValues(credential),
          updatedAt: nowDate(),
        })
        .where(expectedConnection)
        .returning({
          ...metadata,
          auditEventId: vncConnectionAuditSql("connection.updated"),
        }),
    );
    const complete = publication.completion(changed);
    const [updated] = await db
      .with(...publication.ctes, changed, complete)
      .select()
      .from(complete)
      .leftJoin(changed, sql`true`);
    signal.throwIfAborted();
    if (!updated?.updated_vnc_connection) {
      return vncFailure("generationConflict");
    }
    return {
      ok: true as const,
      value: response(updated.updated_vnc_connection, credential),
    };
  },
);

export const updateVncConnection$ = command(
  async (
    { set },
    args: UpdateVncConnectionArgs,
    signal: AbortSignal,
  ): Promise<VncResult<VncConnectionResponse>> => {
    const prepared = await set(prepareUpdateVncConnection$, args, signal);
    signal.throwIfAborted();
    if (!prepared.ok) {
      return prepared;
    }
    const written = await settle(
      set(writeVncConnectionUpdate$, args, prepared.value, signal),
      signal,
    );
    if (written.ok) {
      if (written.value.ok) {
        await set(notifyVncConnectionChange$, args, signal);
      }
      return written.value;
    }
    const reference = referenceViolation(written.error);
    if (
      safeSqlStateCode(written.error) === "22012" ||
      safeSqlStateCode(written.error) === "40P01"
    ) {
      return vncFailure("generationConflict");
    }
    if (reference) {
      return vncFailure(reference);
    }
    throw written.error;
  },
);

export const deleteVncConnection$ = command(
  async (
    { set },
    args: {
      readonly owner: VncOwner;
      readonly connectionId: string;
      readonly expectedGeneration: number;
    },
    signal: AbortSignal,
  ): Promise<VncResult<undefined>> => {
    const db = set(writeDb$);
    const [deleted] = await db
      .delete(vncConnections)
      .where(
        and(
          ownedConnection(args.owner, args.connectionId),
          eq(vncConnections.generation, args.expectedGeneration),
        ),
      )
      .returning({
        id: vncConnections.id,
        auditEventId: vncConnectionAuditSql("connection.deleted"),
      });
    signal.throwIfAborted();
    if (!deleted) {
      const [remaining] = await db
        .select({ id: vncConnections.id })
        .from(vncConnections)
        .where(ownedConnection(args.owner, args.connectionId))
        .limit(1);
      signal.throwIfAborted();
      return vncFailure(
        remaining ? "generationConflict" : "connectionNotFound",
      );
    }
    await set(notifyVncConnectionChange$, args, signal);
    return { ok: true, value: undefined };
  },
);
