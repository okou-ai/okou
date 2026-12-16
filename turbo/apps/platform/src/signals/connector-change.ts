import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorChangedPayloadSchema } from "@okouai/api-contracts/validators/realtime";

export function connectorChangeTarget(payload: unknown) {
  const parsed = connectorChangedPayloadSchema.safeParse(payload);
  if (!parsed.success) {
    return null;
  }
  return "connectorSlug" in parsed.data
    ? { kind: "builtin" as const, connectorSlug: parsed.data.connectorSlug }
    : {
        kind: "custom" as const,
        customConnectorId: parsed.data.customConnectorId,
      };
}

export function isConnectorChangedPayloadFor(
  payload: unknown,
  connectorSlug: ConnectorSlug,
): boolean {
  const target = connectorChangeTarget(payload);
  return target?.kind === "builtin" && target.connectorSlug === connectorSlug;
}
