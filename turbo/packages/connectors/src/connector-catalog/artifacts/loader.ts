import { createHash } from "node:crypto";

import { object, type infer as zInfer, type ZodType } from "zod";

import {
  CONNECTOR_CATALOG_MAX_RAW_BYTES,
  type ConnectorCatalogValidationFailureCode,
} from "../contracts";
import { attempt, parseJson } from "../safe";
import {
  connectorCatalogArtifactSchema,
  SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION,
  type ConnectorCatalogArtifact,
} from "./artifacts";
import {
  connectorCatalogVersionSchema,
  artifactKeySchema,
  digestSchema,
} from "./common";
import { validateConnectorCatalogPublicProjection } from "./public-leak";
import { validateConnectorCatalogArtifact } from "./relationships";
import {
  ConnectorCatalogRelationshipError,
  type ConnectorCatalogRelationshipRule,
} from "./relationship-error";

import { prepareConnectorCatalog } from "./prepare";
import type { CatalogEntry, CatalogValidationView } from "../entry-columns";

const ACTIVE_POINTER_MAX_BYTES = 16 * 1024;

const connectorCatalogActivePointerSchema = object({
  catalogVersion: connectorCatalogVersionSchema,
  catalogKey: artifactKeySchema,
  catalogDigest: digestSchema,
})
  .strict()
  .refine((pointer) => {
    return (
      pointer.catalogKey ===
      `connectors/v${SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION}/releases/${pointer.catalogVersion}/catalog.json`
    );
  }, "Catalog key must match its supported schema and release version");
export type ConnectorCatalogActivePointer = zInfer<
  typeof connectorCatalogActivePointerSchema
>;

export interface ValidatedConnectorCatalogCandidate {
  readonly pointer: ConnectorCatalogActivePointer;
  readonly artifact: ConnectorCatalogArtifact;
  readonly entries: CatalogEntry[];
  readonly byteLength: number;
}

class ConnectorCatalogArtifactError extends Error {
  constructor(
    readonly code: ConnectorCatalogValidationFailureCode,
    readonly relationshipRule?: ConnectorCatalogRelationshipRule,
  ) {
    super(code);
    this.name = "ConnectorCatalogArtifactError";
  }
}

export function connectorCatalogArtifactFailureCode(
  value: unknown,
): ConnectorCatalogValidationFailureCode | undefined {
  return value instanceof ConnectorCatalogArtifactError
    ? value.code
    : undefined;
}

export function connectorCatalogArtifactRelationshipRule(
  value: unknown,
): ConnectorCatalogRelationshipRule | undefined {
  return value instanceof ConnectorCatalogArtifactError
    ? value.relationshipRule
    : undefined;
}

function fail(
  code: ConnectorCatalogValidationFailureCode,
  relationshipRule?: ConnectorCatalogRelationshipRule,
): never {
  throw new ConnectorCatalogArtifactError(code, relationshipRule);
}

function isRecord(value: unknown): value is Readonly<Record<string, unknown>> {
  return typeof value === "object" && value !== null && !Array.isArray(value);
}

function connectorCatalogDigest(bytes: Uint8Array): string {
  return `sha256:${createHash("sha256").update(bytes).digest("hex")}`;
}

function assertDigest(bytes: Uint8Array, expectedDigest: string): void {
  if (connectorCatalogDigest(bytes) !== expectedDigest) {
    fail("digest-mismatch");
  }
}

function decodedJson(bytes: Uint8Array): unknown {
  const decoded = attempt(() => {
    return new TextDecoder("utf-8", { fatal: true }).decode(bytes);
  });
  if (!("ok" in decoded)) {
    fail("invalid-json");
  }
  const value = parseJson(decoded.ok);
  if (value === undefined) {
    fail("invalid-json");
  }
  return value;
}

function parseStrict<T>(
  value: unknown,
  schema: ZodType<T>,
  code: ConnectorCatalogValidationFailureCode,
): T {
  const parsed = schema.safeParse(value);
  if (!parsed.success) {
    fail(code);
  }
  return parsed.data;
}

function assertSupportedArtifactSchema(value: unknown): void {
  if (
    isRecord(value) &&
    typeof value.artifactSchemaVersion === "number" &&
    value.artifactSchemaVersion !== SUPPORTED_CONNECTOR_CATALOG_SCHEMA_VERSION
  ) {
    fail("unsupported-schema");
  }
}

function parseAndValidateCatalog(args: {
  readonly bytes: Uint8Array;
  readonly catalogVersion: string;
}) {
  const json = decodedJson(args.bytes);
  assertSupportedArtifactSchema(json);
  const artifact = parseStrict<ConnectorCatalogArtifact>(
    json,
    connectorCatalogArtifactSchema,
    "invalid-artifact",
  );
  if (artifact.catalogVersion !== args.catalogVersion) {
    fail("invalid-reference");
  }
  const prepared = prepareConnectorCatalog(artifact);
  validateRelationships(prepared);
  return { artifact, entries: prepared.connectors };
}

function validateRelationships(artifact: CatalogValidationView) {
  const publicProjection = attempt(() => {
    validateConnectorCatalogPublicProjection(artifact);
  });
  if (!("ok" in publicProjection)) {
    fail("public-leakage");
  }
  const relationships = attempt(() => {
    validateConnectorCatalogArtifact(artifact);
  });
  if (!("ok" in relationships)) {
    fail(
      "relationship-mismatch",
      relationships.error instanceof ConnectorCatalogRelationshipError
        ? relationships.error.rule
        : undefined,
    );
  }
}

export const CONNECTOR_CATALOG_ACTIVE_MAX_BYTES = ACTIVE_POINTER_MAX_BYTES;

export function parseConnectorCatalogActivePointer(
  bytes: Uint8Array,
): ConnectorCatalogActivePointer {
  if (bytes.length > ACTIVE_POINTER_MAX_BYTES) {
    fail("object-too-large");
  }
  return parseStrict(
    decodedJson(bytes),
    connectorCatalogActivePointerSchema,
    "invalid-pointer",
  );
}

export function validateConnectorCatalogCandidateBytes(args: {
  readonly pointer: ConnectorCatalogActivePointer;
  readonly rawBytes: Uint8Array;
}): ValidatedConnectorCatalogCandidate {
  const pointer = parseStrict(
    args.pointer,
    connectorCatalogActivePointerSchema,
    "invalid-pointer",
  );
  const { rawBytes } = args;
  if (rawBytes.length > CONNECTOR_CATALOG_MAX_RAW_BYTES)
    fail("object-too-large");
  assertDigest(rawBytes, pointer.catalogDigest);
  const { artifact, entries } = parseAndValidateCatalog({
    bytes: rawBytes,
    catalogVersion: pointer.catalogVersion,
  });
  return { pointer, artifact, entries, byteLength: rawBytes.byteLength };
}
