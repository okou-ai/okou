import {
  auditEventSql,
  auditDetailsSql,
  sshConnectionAuditSql,
} from "./audit-event-sql";
import type {
  CreateSshCredentialRequest,
  SshAuthentication,
  SshCredentialResponse,
  SshCredentialSelection,
  UpdateSshCredentialRequest,
} from "@okouai/api-contracts/contracts/ssh-credentials";
import {
  SSH_ERROR_CODES,
  type SshErrorCode,
} from "@okouai/api-contracts/contracts/ssh-errors";
import type { FeatureSwitchContext } from "@okouai/core/feature-switch";
import { sshCredentials } from "@okouai/db/schema/ssh-credential";
import { sshConnections } from "@okouai/db/runtime/ssh-connection";
import { command } from "ccstate";
import { and, asc, count, eq, exists, inArray, sql } from "drizzle-orm";
import {
  pgBooleanDecoder,
  pgIntegerDecoder,
} from "../../lib/db-structured-result";
import { createSshCredentialUpdateReads } from "./ssh-credential-update-query";
import {
  isForeignKeyViolation,
  isUniqueViolation,
  safeSqlStateCode,
} from "../../lib/pg-errors";
import { nowDate } from "../../lib/time";
import { db$, writeDb$ } from "../external/db";
import { settle } from "../utils";
import { encryptStoredSecretValue } from "./crypto.utils";
import { publishSshClientInvalidation } from "./ssh-client-invalidation.service";
import { publishSshRuntimeInvalidation$ } from "./ssh-runtime-wakeup.service";
import { sshCreationResult } from "./ssh-creation.service";

interface Owner {
  readonly orgId: string;
  readonly userId: string;
}
type SshResult<T> =
  | { readonly ok: true; readonly value: T }
  | {
      readonly ok: false;
      readonly kind: "bad_request" | "not_found" | "conflict";
      readonly code: SshErrorCode;
      readonly message: string;
    };
const failures = {
  notFound: {
    kind: "not_found",
    code: SSH_ERROR_CODES.CREDENTIAL_NOT_FOUND,
    message: "SSH credential not found",
  },
  conflict: {
    kind: "conflict",
    code: SSH_ERROR_CODES.CREDENTIAL_REVISION_CONFLICT,
    message: "SSH credential was modified by another request",
  },
  inUse: {
    kind: "conflict",
    code: SSH_ERROR_CODES.CREDENTIAL_IN_USE,
    message: "SSH credential is used by a host",
  },
  exhausted: {
    kind: "conflict",
    code: SSH_ERROR_CODES.REVISION_EXHAUSTED,
    message: "SSH configuration revision limit reached",
  },
} as const;
export function sshCredentialFailure(reason: keyof typeof failures) {
  return { ok: false as const, ...failures[reason] };
}
/** The RESTRICT credential FK reports 23001; a NO ACTION check reports 23503. */
export function isSshCredentialReferenceViolation(error: unknown): boolean {
  return (
    error instanceof Error &&
    typeof error.cause === "object" &&
    error.cause !== null &&
    "constraint" in error.cause &&
    error.cause.constraint === "ssh_connections_credential_owner_fk" &&
    (isForeignKeyViolation(error) ||
      ("code" in error.cause && error.cause.code === "23001"))
  );
}
const sshCredentialMetadata = Object.freeze({
  id: sshCredentials.id,
  name: sshCredentials.name,
  username: sshCredentials.username,
  authMethod: sshCredentials.authMethod,
  revision: sshCredentials.revision,
  createdAt: sshCredentials.createdAt,
  updatedAt: sshCredentials.updatedAt,
});
type Metadata = Pick<
  typeof sshCredentials.$inferSelect,
  keyof typeof sshCredentialMetadata
>;
export function ownedSshCredential(owner: Owner, id: string) {
  return and(
    eq(sshCredentials.id, id),
    eq(sshCredentials.orgId, owner.orgId),
    eq(sshCredentials.userId, owner.userId),
  );
}
function response(
  row: Metadata,
  hosts: SshCredentialResponse["hosts"],
): SshCredentialResponse {
  return {
    id: row.id,
    name: row.name,
    username: row.username,
    authMethod: row.authMethod,
    revision: row.revision,
    createdAt: row.createdAt.toISOString(),
    updatedAt: row.updatedAt.toISOString(),
    hosts,
  };
}
function capturedHostLabels(
  captures: readonly {
    readonly host: { readonly id: string; readonly displayName: string } | null;
  }[],
) {
  return captures.flatMap(({ host }) => {
    return host === null
      ? []
      : [{ id: host.id, displayName: host.displayName }];
  });
}
function credentialAudit(
  action: "credential.created" | "credential.updated" | "credential.deleted",
) {
  return auditEventSql({
    orgId: sshCredentials.orgId,
    userId: sshCredentials.userId,
    type: "remote_device",
    action,
    connectionKind: "ssh",
    details: auditDetailsSql({
      credentialId: sshCredentials.id,
      displayName: sshCredentials.name,
    }),
  }).as("audit_event_id");
}
export const listSshCredentials$ = command(
  async (
    { set },
    owner: Owner,
    signal: AbortSignal,
  ): Promise<SshCredentialResponse[]> => {
    const db = set(writeDb$);
    const rows = await db
      .select({
        credential: sshCredentialMetadata,
        host: {
          id: sshConnections.id,
          displayName: sshConnections.displayName,
        },
      })
      .from(sshCredentials)
      .leftJoin(
        sshConnections,
        and(
          eq(sshConnections.credentialId, sshCredentials.id),
          eq(sshConnections.orgId, sshCredentials.orgId),
          eq(sshConnections.userId, sshCredentials.userId),
        ),
      )
      .where(
        and(
          eq(sshCredentials.orgId, owner.orgId),
          eq(sshCredentials.userId, owner.userId),
        ),
      )
      .orderBy(
        asc(sshCredentials.createdAt),
        asc(sshCredentials.id),
        asc(sshConnections.id),
      );
    signal.throwIfAborted();
    const values = new Map<string, SshCredentialResponse>();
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
async function encryptAuthentication(
  auth: SshAuthentication,
  context: FeatureSwitchContext,
) {
  if (auth.method === "password") {
    return {
      authMethod: auth.method,
      encryptedPrivateKey: null,
      encryptedPassphrase: null,
      encryptedPassword: await encryptStoredSecretValue(auth.password, context),
    };
  }
  return {
    authMethod: auth.method,
    encryptedPassword: null,
    encryptedPrivateKey: await encryptStoredSecretValue(
      auth.privateKey,
      context,
    ),
    encryptedPassphrase:
      auth.passphrase === null
        ? null
        : await encryptStoredSecretValue(auth.passphrase, context),
  };
}
async function prepareCredential(
  body: CreateSshCredentialRequest,
  context: FeatureSwitchContext,
) {
  return {
    name: body.name,
    username: body.username,
    ...(await encryptAuthentication(body.authentication, context)),
  };
}
export async function prepareSshCredentialSelection(
  selection: SshCredentialSelection,
  context: FeatureSwitchContext,
) {
  return "id" in selection
    ? { id: selection.id }
    : { create: await prepareCredential(selection.create, context) };
}
export const createSshCredential$ = command(
  async (
    { get, set },
    args: {
      readonly owner: Owner;
      readonly body: CreateSshCredentialRequest;
      readonly id: string;
      readonly featureContext: FeatureSwitchContext;
    },
  ): Promise<SshResult<SshCredentialResponse | undefined>> => {
    const db = set(writeDb$);
    const prepared = await prepareCredential(args.body, args.featureContext);
    const [existing] = await get(db$)
      .select({
        orgId: sshCredentials.orgId,
        userId: sshCredentials.userId,
      })
      .from(sshCredentials)
      .where(eq(sshCredentials.id, args.id));
    const creation = sshCreationResult(args.owner, existing);
    if (!creation.ok) {
      return creation;
    }
    if (!creation.value) {
      return { ok: true, value: undefined };
    }
    // The primary key, not the unlocked preflight, arbitrates concurrent creates.
    const inserted = await settle(
      db
        .insert(sshCredentials)
        .values({ ...args.owner, ...prepared, id: args.id })
        .returning({
          ...sshCredentialMetadata,
          auditEventId: credentialAudit("credential.created"),
        }),
    );
    if (!inserted.ok) {
      if (!isUniqueViolation(inserted.error, "ssh_credentials_pkey")) {
        throw inserted.error;
      }
      const [existing] = await get(db$)
        .select({ orgId: sshCredentials.orgId, userId: sshCredentials.userId })
        .from(sshCredentials)
        .where(eq(sshCredentials.id, args.id));
      const creation = sshCreationResult(args.owner, existing);
      return creation.ok && existing
        ? { ok: true, value: undefined }
        : {
            ok: false,
            kind: "conflict",
            code: SSH_ERROR_CODES.RESOURCE_ID_CONFLICT,
            message:
              "This resource ID cannot be used for this SSH configuration.",
          };
    }
    const [created] = inserted.value;
    if (!created) {
      throw new Error("SSH credential insert returned no row");
    }
    await publishSshClientInvalidation(args.owner);
    return { ok: true, value: response(created, []) };
  },
);
export interface UpdateSshCredentialArgs {
  readonly owner: Owner;
  readonly credentialId: string;
  readonly body: UpdateSshCredentialRequest;
  readonly featureContext: FeatureSwitchContext;
}

const MAX_SSH_REVISION = 2_147_483_647;
function ownerHostsUsingCredential(owner: Owner, credentialId: string) {
  return and(
    eq(sshConnections.credentialId, credentialId),
    eq(sshConnections.orgId, owner.orgId),
    eq(sshConnections.userId, owner.userId),
  );
}

// Preparation does not own a transaction or return a database executor.
const prepareSshCredentialUpdate$ = command(
  async (
    { set },
    args: UpdateSshCredentialArgs,
  ): Promise<
    SshResult<{
      readonly encrypted:
        Awaited<ReturnType<typeof encryptAuthentication>> | undefined;
      readonly hosts: SshCredentialResponse["hosts"];
    }>
  > => {
    const db = set(writeDb$);
    const [initial] = await db
      .select(sshCredentialMetadata)
      .from(sshCredentials)
      .where(ownedSshCredential(args.owner, args.credentialId));
    if (!initial) {
      return sshCredentialFailure("notFound");
    }
    if (initial.revision !== args.body.expectedRevision) {
      return sshCredentialFailure("conflict");
    }
    if (initial.revision === MAX_SSH_REVISION) {
      return sshCredentialFailure("exhausted");
    }
    const hosts = await db
      .select({
        id: sshConnections.id,
        displayName: sshConnections.displayName,
        generation: sshConnections.generation,
      })
      .from(sshConnections)
      .where(ownerHostsUsingCredential(args.owner, args.credentialId))
      .orderBy(asc(sshConnections.id));
    const effectiveChange =
      args.body.authentication !== undefined ||
      (args.body.username !== undefined &&
        args.body.username !== initial.username);
    if (
      effectiveChange &&
      hosts.some((host) => {
        return host.generation === MAX_SSH_REVISION;
      })
    ) {
      return sshCredentialFailure("exhausted");
    }
    const encrypted =
      args.body.authentication === undefined
        ? undefined
        : await encryptAuthentication(
            args.body.authentication,
            args.featureContext,
          );
    return {
      ok: true,
      value: {
        encrypted,
        // This public projection remains the preparation-time observation.
        // The atomic statement independently retains its current write set.
        hosts: hosts.map(({ id, displayName }) => {
          return { id, displayName };
        }),
      },
    };
  },
);

const commitSshCredentialUpdate$ = command(
  async (
    { set },
    args: UpdateSshCredentialArgs,
    encrypted: Awaited<ReturnType<typeof encryptAuthentication>> | undefined,
    clocks: {
      readonly hostUpdatedAt: Date;
      readonly credentialUpdatedAt: Date;
    },
  ) => {
    const db = set(writeDb$);
    const reads = createSshCredentialUpdateReads(args);
    const rotated = db.$with("rotated_ssh_credential_hosts").as(
      db
        .update(sshConnections)
        .set({
          generation: sql`${sshConnections.generation} + 1`,
          updatedAt: clocks.hostUpdatedAt,
        })
        .from(reads.hosts)
        .where(
          and(
            ownerHostsUsingCredential(args.owner, args.credentialId),
            eq(sshConnections.id, reads.hosts.id),
            eq(sshConnections.generation, reads.hosts.generation),
            inArray(
              sshConnections.id,
              db.select({ id: reads.hosts.id }).from(reads.hosts),
            ),
            exists(
              db
                .select({ id: reads.eligible.id })
                .from(reads.eligible)
                .innerJoin(
                  reads.current,
                  eq(reads.current.id, reads.eligible.id),
                )
                .where(reads.effective),
            ),
          ),
        )
        .returning({
          id: sshConnections.id,
          auditEventId: sshConnectionAuditSql("connection.updated"),
        }),
    );
    // A mismatch aborts the whole statement, including any Host writes.
    const complete =
      sql`1 / CASE WHEN NOT ${exists(db.select({ id: reads.eligible.id }).from(reads.eligible))} OR NOT ${reads.effective} OR (${db.select({ count: count() }).from(rotated)}) = (${db.select({ count: count() }).from(reads.hosts)}) THEN 1 ELSE 0 END`.mapWith(
        pgIntegerDecoder,
      );
    const changed = db.$with("updated_ssh_credential").as(
      db
        .update(sshCredentials)
        .set({
          name: args.body.name,
          username: args.body.username,
          ...encrypted,
          revision: sql`${sshCredentials.revision} + 1`,
          updatedAt: clocks.credentialUpdatedAt,
        })
        .from(reads.current)
        .where(
          and(
            ownedSshCredential(args.owner, args.credentialId),
            eq(sshCredentials.id, reads.current.id),
            eq(sshCredentials.revision, args.body.expectedRevision),
            exists(db.select({ id: reads.eligible.id }).from(reads.eligible)),
            eq(complete, 1),
          ),
        )
        .returning({
          ...sshCredentialMetadata,
          auditEventId: credentialAudit("credential.updated"),
        }),
    );
    const committed = await settle(
      db
        .with(...reads.ctes, rotated, changed)
        .select({
          current: { ...reads.current._.selectedFields },
          changed: { ...changed._.selectedFields },
          host: { ...reads.hosts._.selectedFields },
          effective: reads.effective.mapWith(pgBooleanDecoder),
          complete:
            sql`1 / CASE WHEN (${db.select({ count: count() }).from(changed)}) = (${db.select({ count: count() }).from(reads.eligible)}) THEN 1 ELSE 0 END`.mapWith(
              pgIntegerDecoder,
            ),
        })
        .from(reads.current)
        .leftJoin(changed, eq(changed.id, reads.current.id))
        .leftJoin(reads.hosts, sql`true`)
        .orderBy(asc(reads.hosts.id)),
    );
    if (!committed.ok) {
      if (
        safeSqlStateCode(committed.error) === "22012" ||
        safeSqlStateCode(committed.error) === "40P01"
      ) {
        return sshCredentialFailure("conflict");
      }
      throw committed.error;
    }
    const captures = committed.value;
    const [captured] = captures;
    if (!captured) {
      return sshCredentialFailure("notFound");
    }
    if (!captured.changed) {
      if (
        captured.current.revision === MAX_SSH_REVISION ||
        (captured.effective &&
          captures.some(({ host }) => {
            return host?.generation === MAX_SSH_REVISION;
          }))
      ) {
        return sshCredentialFailure("exhausted");
      }
      return sshCredentialFailure("conflict");
    }
    const hosts = capturedHostLabels(captures);
    return {
      ok: true as const,
      value: {
        row: captured.changed,
        hosts,
        invalidate: captured.effective && hosts.length > 0,
      },
    };
  },
);

export const updateSshCredential$ = command(
  async (
    { set },
    args: UpdateSshCredentialArgs,
  ): Promise<SshResult<SshCredentialResponse>> => {
    const prepared = await set(prepareSshCredentialUpdate$, args);
    if (!prepared.ok) {
      return prepared;
    }
    const clocks = { hostUpdatedAt: nowDate(), credentialUpdatedAt: nowDate() };
    const updated = await set(
      commitSshCredentialUpdate$,
      args,
      prepared.value.encrypted,
      clocks,
    );
    if (!updated.ok) {
      return updated;
    }
    if (updated.value.invalidate) {
      await set(publishSshRuntimeInvalidation$, {
        ...args.owner,
        connectionId: null,
      });
    } else {
      await publishSshClientInvalidation(args.owner);
    }
    return {
      ok: true,
      value: response(updated.value.row, prepared.value.hosts),
    };
  },
);
export const deleteSshCredential$ = command(
  async (
    { set },
    args: {
      readonly owner: Owner;
      readonly credentialId: string;
      readonly expectedRevision: number;
    },
  ): Promise<SshResult<undefined>> => {
    const db = set(writeDb$);
    // DELETE owns the exclusive credential fence; the restrictive FK performs
    // the reference check without taking Host row locks. Late bindings fail the
    // statement rather than requiring an application-owned transaction.
    const deletion = await settle(
      db
        .delete(sshCredentials)
        .where(
          and(
            ownedSshCredential(args.owner, args.credentialId),
            eq(sshCredentials.revision, args.expectedRevision),
          ),
        )
        .returning({
          id: sshCredentials.id,
          auditEventId: credentialAudit("credential.deleted"),
        }),
    );
    if (!deletion.ok) {
      if (isSshCredentialReferenceViolation(deletion.error)) {
        return sshCredentialFailure("inUse");
      }
      throw deletion.error;
    }
    if (deletion.value.length === 0) {
      const [remaining] = await db
        .select({ id: sshCredentials.id })
        .from(sshCredentials)
        .where(ownedSshCredential(args.owner, args.credentialId))
        .limit(1);
      return sshCredentialFailure(remaining ? "conflict" : "notFound");
    }
    await publishSshClientInvalidation(args.owner);
    return { ok: true, value: undefined };
  },
);
