import type {
  AuditActorType,
  AuditEvent,
  AuditOutcome,
} from "@okouai/api-contracts/contracts/audit-events";
import { buttonVariants, cn, Skeleton, surfaceVariants } from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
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
import type { MouseEvent, ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { closeSettingsModal$ } from "../../signals/okou-page/settings/settings-dialog.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { Link } from "../router/link.tsx";
import { shouldHandleLinkClick } from "../router/link-click.ts";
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

// Every audit tab lists the same collapsible row. An open row becomes one tile
// around its header and panel, hovering its header layers the ordinary hover
// over that whole tile, and the hairlines touching it step aside. A header-only
// hover would detach the header from its open panel. Collapsed rows keep the
// plain header hover. The hairline takes its 1px whether or not it shows, so
// opening a row never moves the rows around it.
export const AUDIT_ROW_CLASS =
  "rounded-xl transition-colors not-first:before:mx-3 not-first:before:block not-first:before:h-px not-first:before:bg-divider/50 max-sm:not-first:before:mx-2.5 data-open:bg-state-hover/70 data-open:before:invisible [[data-open]+&]:before:invisible [@media(hover:hover)]:data-open:has-[>button:hover]:bg-state-hover-overlay";

// The Current permissions search field, which the tab's no-results state
// focuses once it clears the query and unmounts its own button.
export const AUDIT_PERMISSION_SEARCH_ID = "audit-permission-search";

export const AUDIT_ROW_TRIGGER_CLASS =
  "group flex w-full items-center gap-3 rounded-xl px-3 py-3 text-left outline-none transition-colors not-data-panel-open:hover:bg-state-hover focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring max-sm:gap-2.5 max-sm:px-2.5";

export function runAuditCommand(promise: Promise<unknown>): void {
  detach(awaitVoid(promise), Reason.DomCallback);
}

const SKELETON_ROWS = [0, 1, 2, 3, 4, 5] as const;

/**
 * The artifacts list skeleton: a heading over the inset rows it stands for.
 * Both the activity and the permissions tabs load into it.
 */
export function AuditRowsSkeleton({ label }: { readonly label: string }) {
  return (
    <div role="status" aria-label={label}>
      <div className="mb-3 flex h-5 items-center">
        <Skeleton className="h-3.5 w-20" />
      </div>
      <div className={surfaceVariants({ className: "overflow-hidden p-2" })}>
        {SKELETON_ROWS.map((index) => {
          return (
            <div key={index}>
              {index > 0 ? <div className="mx-3 h-px bg-divider/50" /> : null}
              <div className="flex items-center gap-3 px-3 py-3">
                <Skeleton className="size-8 shrink-0 rounded-lg" />
                <div className="flex min-w-0 flex-1 flex-col gap-2">
                  <Skeleton className="h-3.5 w-2/5" />
                  <Skeleton className="h-3 w-1/4" />
                </div>
                <Skeleton className="h-3 w-10" />
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}

/**
 * The workflow and artifact list states: one surface holding the product's
 * empty illustration, a title, one sentence and a small button. A failed read
 * keeps the same footprint without the illustration, as the artifact library
 * does, so a retry that lands either way does not move.
 */
export function AuditStateSurface({
  role,
  image,
  title,
  description,
  children,
}: {
  readonly role: "alert" | "status";
  readonly image?: string;
  readonly title: string;
  readonly description?: string;
  readonly children?: ReactNode;
}) {
  return (
    <div
      role={role}
      className={surfaceVariants({
        className:
          "flex min-h-[20rem] flex-col items-center justify-center px-6 text-center",
      })}
    >
      {image && (
        <img src={image} alt="" className="mb-3 h-24 w-36 object-contain" />
      )}
      <h3 className="text-sm font-medium text-foreground">{title}</h3>
      {description && (
        <p className="mt-1 max-w-md text-sm text-muted-foreground">
          {description}
        </p>
      )}
      {children}
    </div>
  );
}

export function ViewConnectorsLink() {
  const { t } = useTranslation();
  const closeSettings = useSet(closeSettingsModal$);
  return (
    <Link
      pathname={ROUTES.connectors}
      onClick={(clickEvent: MouseEvent<HTMLAnchorElement>) => {
        if (shouldHandleLinkClick(clickEvent)) {
          closeSettings();
        }
      }}
      className={cn(
        buttonVariants({ variant: "neutral", size: "sm" }),
        "mt-4 no-underline",
      )}
    >
      {t(($) => {
        return $.auditHistory.states.viewConnectors;
      })}
    </Link>
  );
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
