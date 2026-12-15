import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import type {
  WorkflowRecap,
  WorkflowRecapCard,
} from "@okouai/api-contracts/validators/workflow-recap";
import { Button, cn, surfaceVariants } from "@okouai/ui";
import {
  Bell,
  Bot,
  Calendar,
  ChartColumn,
  Check,
  ChevronDown,
  ChevronRight,
  ChevronUp,
  Code,
  Database,
  FileText,
  Globe,
  LayoutGrid,
  Mail,
  MessageSquare,
  Palette,
  Search,
  Sparkles,
  TrendingUp,
  Users,
  Workflow,
  Zap,
  type LucideIcon,
} from "lucide-react";
import { useTranslation } from "react-i18next";
import { appendCapturedPreviewBypassToUrl } from "../../lib/preview-bypass-cookie.ts";
import { resolveApiBaseForTarget } from "../../signals/api-base.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import { ChatCard } from "../okou-page/components/chat-card.tsx";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { Link } from "../router/link.tsx";

const icons = Object.freeze(
  new Map<string, LucideIcon>([
    ["bell", Bell],
    ["bot", Bot],
    ["calendar", Calendar],
    ["chart-column", ChartColumn],
    ["code", Code],
    ["database", Database],
    ["file-text", FileText],
    ["globe", Globe],
    ["layout-grid", LayoutGrid],
    ["mail", Mail],
    ["message-square", MessageSquare],
    ["palette", Palette],
    ["search", Search],
    ["sparkles", Sparkles],
    ["trending-up", TrendingUp],
    ["users", Users],
    ["workflow", Workflow],
    ["zap", Zap],
  ]),
);

const brands = Object.freeze(
  new Map([
    ["github", "GitHub"],
    ["linkedin", "LinkedIn"],
    ["openai", "OpenAI"],
    ["youtube", "YouTube"],
    ["hubspot", "HubSpot"],
    ["posthog", "PostHog"],
    ["gmail", "Gmail"],
  ]),
);

function RecapConnector({
  slug,
  compact,
}: {
  readonly slug: string;
  readonly compact: boolean;
}) {
  const label =
    brands.get(slug) ??
    slug
      .split("-")
      .map((part) => {
        return part.charAt(0).toUpperCase() + part.slice(1);
      })
      .join(" ");
  const url = new URL(
    connectorCatalogContract.icon.path.replace(
      ":connectorSlug",
      encodeURIComponent(slug),
    ),
    resolveApiBaseForTarget("api"),
  );
  appendCapturedPreviewBypassToUrl(url);
  const base = cn(
    "inline-flex max-w-full items-center gap-1.5 text-xs font-medium text-foreground",
    compact
      ? "rounded-md border border-border p-1"
      : "rounded-lg bg-muted px-2 py-1.5",
  );
  return (
    <span className="inline-flex max-w-full">
      <span
        className={cn(base, "peer/recap-tool has-[img[hidden]]:hidden")}
        title={label}
      >
        <ConnectorIcon
          icon={{ url: url.href, invertInDarkMode: false }}
          size={compact ? 13 : 16}
        />
        <span className={compact ? "sr-only" : "min-w-0"}>{label}</span>
      </span>
      <span
        className={cn(
          base,
          "hidden peer-has-[img[hidden]]/recap-tool:inline-flex",
        )}
        title={label}
      >
        <span
          aria-hidden
          className={cn(
            "inline-flex shrink-0 items-center justify-center rounded bg-muted-foreground/15 text-muted-foreground",
            compact ? "size-[13px]" : "size-4",
          )}
        >
          {label.charAt(0)}
        </span>
        <span className={compact ? "sr-only" : "min-w-0"}>{label}</span>
      </span>
    </span>
  );
}

function recapIcon(icon: string | undefined): LucideIcon {
  return icons.get(icon ?? "") ?? Workflow;
}

export function WorkflowRecapIcon({
  icon,
  size,
  className,
}: {
  readonly icon: string | undefined;
  readonly size: number;
  readonly className?: string;
}) {
  const Icon = recapIcon(icon);
  return (
    <span
      className={cn(
        "flex shrink-0 items-center justify-center",
        Icon === TrendingUp || Icon === Zap
          ? "bg-orange-500/10 text-orange-600 dark:text-orange-400"
          : "bg-teal-500/10 text-teal-700 dark:text-teal-400",
        className,
      )}
    >
      <Icon size={size} aria-hidden />
    </span>
  );
}

function RecapSteps({
  steps,
  connected,
}: {
  readonly steps: readonly (WorkflowRecap["steps"][number] & {
    readonly number: number;
  })[];
  readonly connected: boolean;
}) {
  return (
    <ol className="m-0 flex list-none flex-col gap-4 p-0">
      {steps.map((step) => {
        return (
          <li
            key={step.number}
            className={cn(
              "flex gap-2.5",
              connected &&
                "relative not-last:before:absolute not-last:before:top-6 not-last:before:-bottom-3 not-last:before:left-2.5 not-last:before:w-px not-last:before:-translate-x-1/2 not-last:before:bg-divider",
            )}
          >
            <span
              aria-hidden
              className="flex size-5 shrink-0 items-center justify-center rounded-full bg-muted text-xs font-medium text-muted-foreground"
            >
              {step.number}
            </span>
            <div className="min-w-0 flex-1">
              <div className="flex flex-wrap items-center gap-1">
                <span className="mr-1 font-semibold">{step.title}</span>
                {[...new Set(step.connectors)].map((slug) => {
                  return <RecapConnector key={slug} slug={slug} compact />;
                })}
              </div>
              {step.description && (
                <div className="mt-1 text-muted-foreground">
                  {step.description}
                </div>
              )}
            </div>
          </li>
        );
      })}
    </ol>
  );
}

function RecapOutputs({ outputs }: { readonly outputs: readonly string[] }) {
  if (outputs.length === 0) {
    return null;
  }
  return (
    <div className="flex flex-wrap gap-1.5 border-t border-border pt-3.5">
      {[...new Set(outputs)].map((output) => {
        return (
          <span
            key={output}
            className="inline-flex max-w-full items-center gap-1 rounded-md bg-green-600/10 px-2 py-1 text-xs font-medium text-green-800 dark:text-green-300"
          >
            <Check size={13} aria-hidden className="shrink-0" />
            {output}
          </span>
        );
      })}
    </div>
  );
}

function numberedSteps(recap: WorkflowRecap) {
  return recap.steps.map((step, index) => {
    return { ...step, number: index + 1 };
  });
}

export function WorkflowRecapView({
  card,
  source,
}: {
  readonly card: WorkflowRecapCard;
  readonly source: "chat" | "shared";
}) {
  const { name, displayName, workflowId, recap } = card;
  const connectors = [
    ...new Set(
      recap.steps.flatMap((step) => {
        return step.connectors ?? [];
      }),
    ),
  ];
  const title = (
    <>
      <WorkflowRecapIcon
        icon={recap.icon}
        size={21}
        className="size-10 rounded-xl"
      />
      <span className="flex min-w-0 flex-1 flex-col gap-0.5">
        <span className="text-base leading-6 font-semibold">
          {displayName || name}
        </span>
        {displayName && displayName !== name && (
          <span className="font-mono text-xs text-muted-foreground">
            {name}
          </span>
        )}
      </span>
    </>
  );
  return (
    <ChatCard className="flex w-full min-w-0 flex-col gap-4 p-4 text-sm leading-5 wrap-anywhere text-foreground @sm:p-5">
      {source === "chat" && workflowId ? (
        <Link
          pathname={ROUTES.workflowDetailVisualization}
          options={{ pathParams: { workflowId } }}
          className="-m-2 flex items-center gap-3 rounded-xl p-2 text-foreground no-underline transition-colors hover:bg-state-hover focus-visible:bg-state-hover"
        >
          {title}
          <ChevronRight
            className="shrink-0 text-muted-foreground"
            size={18}
            aria-hidden
          />
        </Link>
      ) : (
        <div className="flex items-center gap-3">{title}</div>
      )}
      {connectors.length > 0 && (
        <div className="flex flex-wrap gap-2">
          {connectors.map((slug) => {
            return <RecapConnector key={slug} slug={slug} compact={false} />;
          })}
        </div>
      )}
      <RecapSteps steps={numberedSteps(recap)} connected={false} />
      <RecapOutputs outputs={recap.outputs} />
    </ChatCard>
  );
}

// Long recaps keep the first steps visible so the flow stays scannable.
const FOLD_AFTER_STEPS = 6;
const FOLDED_VISIBLE_STEPS = 5;

/** The workflow detail flow: the recap without the title and connector summary
 * that the page header and each step already show. */
export function WorkflowRecapFlow({
  recap,
  expanded,
  onExpandedChange,
}: {
  readonly recap: WorkflowRecap;
  readonly expanded: boolean;
  readonly onExpandedChange: (expanded: boolean) => void;
}) {
  const { t } = useTranslation();
  const steps = numberedSteps(recap);
  const foldable = steps.length > FOLD_AFTER_STEPS;
  const visibleSteps =
    foldable && !expanded ? steps.slice(0, FOLDED_VISIBLE_STEPS) : steps;
  return (
    <div
      className={surfaceVariants({
        className:
          "flex min-w-0 flex-col gap-4 p-4 text-sm leading-5 wrap-anywhere text-foreground sm:p-5",
      })}
    >
      <RecapSteps steps={visibleSteps} connected />
      {foldable ? (
        <Button
          type="button"
          variant="quiet"
          size="xs"
          className="-mt-1 -ml-2 gap-1.5 self-start px-2 text-xs font-normal text-muted-foreground hover:bg-state-hover [&_svg]:size-3"
          aria-expanded={expanded}
          onClick={() => {
            onExpandedChange(!expanded);
          }}
        >
          {expanded ? <ChevronUp size={12} /> : <ChevronDown size={12} />}
          {expanded
            ? t(($) => {
                return $.workflows.detail.overview.showFewerSteps;
              })
            : t(
                ($) => {
                  return $.workflows.detail.overview.showMoreSteps;
                },
                { remaining: steps.length - FOLDED_VISIBLE_STEPS },
              )}
        </Button>
      ) : null}
      <RecapOutputs outputs={recap.outputs} />
    </div>
  );
}
