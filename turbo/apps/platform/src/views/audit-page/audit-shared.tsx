import type {
  AuditActorType,
  AuditEvent,
  AuditOutcome,
} from "@okouai/api-contracts/contracts/audit-events";
import { cn } from "@okouai/ui";
import { useGet, useLastLoadable } from "ccstate-react";
import {
  Ban,
  Bot,
  CheckCircle2,
  CircleAlert,
  Laptop,
  Monitor,
  Plug,
  Settings2,
  ShieldCheck,
  Smartphone,
  Terminal,
  UserRound,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { resolveEventPrimaryResource } from "../../signals/audit-page/audit-page-model.ts";
import { assistantName$ } from "../../signals/branding.ts";
import { auditConnectorMetadata$ } from "../../signals/audit-page/audit-connector-metadata.ts";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { CustomConnectorIcon } from "../okou-page/components/settings/custom-connector-icon.tsx";
import { detach, Reason } from "../../signals/utils.ts";
import {
  auditActorText,
  auditConnectionKindText,
  auditOutcomeText,
  verificationLabel,
} from "./audit-labels.ts";

async function awaitVoid(promise: Promise<unknown>): Promise<void> {
  await promise;
}

export function runAuditCommand(promise: Promise<unknown>): void {
  detach(awaitVoid(promise), Reason.DomCallback);
}

export function useAuditResourceLine(event: AuditEvent): {
  readonly primary: string;
  readonly line: string;
  readonly deleted: boolean;
} {
  const { t } = useTranslation();
  const connector = useAuditConnector(event);
  if (event.type === "security") {
    const primary = verificationLabel(event.details.operation);
    return { primary, line: primary, deleted: false };
  }
  const fromRecord = resolveEventPrimaryResource(
    event,
    t(($) => {
      return $.auditHistory.fallbacks.connector;
    }),
    t(($) => {
      return $.auditHistory.fallbacks.remoteDevice;
    }),
  );
  // The catalog spells a built-in connector's name ("GitHub"); the record
  // only has its slug.
  const resolved =
    event.type === "connector" && !event.customConnectorId && connector?.label
      ? { ...fromRecord, name: connector.label }
      : fromRecord;
  const kindLabel = event.connectionKind
    ? auditConnectionKindText(event.connectionKind)
    : null;
  const parts = [resolved.name];
  if (resolved.secondary) {
    parts.push(resolved.secondary);
  } else if (kindLabel && event.type === "remote_device") {
    parts.push(kindLabel);
  }
  if (resolved.deleted) {
    parts.push(
      t(($) => {
        return $.auditHistory.deletedMarker;
      }),
    );
  }
  return {
    primary: resolved.name,
    line: parts.join(" · "),
    deleted: resolved.deleted,
  };
}

export function useAuditConnector(event: AuditEvent) {
  // Keep the names and icons already known while a filter change reloads the
  // list, so the rows that stay on screen do not fall back to slugs.
  const metadata = useLastLoadable(auditConnectorMetadata$);
  return metadata.state === "hasData" && event.connectorSlug
    ? metadata.data.get(event.connectorSlug)
    : undefined;
}

const AUDIT_CONNECTION_ICONS = {
  ssh: Terminal,
  vnc: Monitor,
  ios: Smartphone,
  desktop: Laptop,
} as const;

export function AuditResourceIcon({ event }: { readonly event: AuditEvent }) {
  const connector = useAuditConnector(event);
  const resource = useAuditResourceLine(event);
  const Icon =
    event.type === "security"
      ? ShieldCheck
      : event.type === "connector"
        ? Plug
        : event.connectionKind
          ? AUDIT_CONNECTION_ICONS[event.connectionKind]
          : Laptop;

  return (
    <span
      aria-hidden="true"
      title={connector?.label ?? resource.primary}
      className="flex size-8 shrink-0 items-center justify-center rounded-lg bg-nested-fill text-muted-foreground"
    >
      {event.type === "connector" && event.customConnectorId ? (
        <CustomConnectorIcon
          id={event.customConnectorId}
          displayName={event.customConnectorName ?? resource.primary}
          size={20}
        />
      ) : event.type === "connector" && connector ? (
        <ConnectorIcon icon={connector.icon} size={20} />
      ) : (
        <Icon className="size-4" />
      )}
    </span>
  );
}

export function AuditOutcome({ outcome }: { readonly outcome: AuditOutcome }) {
  useTranslation();
  const Icon =
    outcome === "success"
      ? CheckCircle2
      : outcome === "denied"
        ? Ban
        : CircleAlert;
  const toneClass =
    outcome === "success"
      ? "text-emerald-700 dark:text-emerald-400"
      : outcome === "denied"
        ? "text-amber-700 dark:text-amber-400"
        : "text-destructive";

  return (
    <span className="inline-flex items-center gap-1.5 whitespace-nowrap text-xs text-foreground">
      <Icon className={cn("size-3.5 shrink-0", toneClass)} aria-hidden="true" />
      <span>{auditOutcomeText(outcome)}</span>
    </span>
  );
}

export function AuditActor({
  actorType,
}: {
  readonly actorType: AuditActorType;
}) {
  useTranslation();
  const assistantName = useGet(assistantName$);
  const Icon =
    actorType === "user" ? UserRound : actorType === "agent" ? Bot : Settings2;

  return (
    <span className="inline-flex items-center gap-1.5 whitespace-nowrap">
      <Icon
        className="size-3.5 shrink-0 text-muted-foreground"
        aria-hidden="true"
      />
      <span>{auditActorText(actorType, assistantName)}</span>
    </span>
  );
}
