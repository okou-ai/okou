import { connectorCatalogContract } from "@okouai/api-contracts/client/connector-catalog";
import type { WorkflowRecapCard } from "@okouai/api-contracts/validators/workflow-recap";
import { cn } from "@okouai/ui";
import {
  Bell,
  Bot,
  Calendar,
  ChartColumn,
  Check,
  ChevronRight,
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
  interactive,
}: {
  readonly slug: string;
  readonly compact: boolean;
  readonly interactive: boolean;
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
  const content = (
    <>
      <ConnectorIcon
        icon={{ url: url.href, invertInDarkMode: false }}
        size={compact ? 13 : 16}
      />
      <span className={compact ? "sr-only" : "min-w-0"}>{label}</span>
    </>
  );
  const base = cn(
    "inline-flex max-w-full items-center gap-1.5 text-xs font-medium text-foreground",
    compact
      ? "rounded-md border border-border p-1"
      : "rounded-lg bg-muted px-2 py-1.5",
  );
  const mark = cn(base, "peer/recap-tool has-[img[hidden]]:hidden");
  return (
    <span className="inline-flex max-w-full">
      {interactive ? (
        <Link
          pathname={ROUTES.connectors}
          options={{ searchParams: new URLSearchParams({ keywords: slug }) }}
          title={label}
          className={cn(mark, "no-underline hover:bg-accent")}
        >
          {content}
        </Link>
      ) : (
        <span className={mark} title={label}>
          {content}
        </span>
      )}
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

export function WorkflowRecapView({
  card,
  source,
}: {
  readonly card: WorkflowRecapCard;
  readonly source: "chat" | "shared" | "detail";
}) {
  const { name, displayName, workflowId, recap } = card;
  const Icon = icons.get(recap.icon ?? "") ?? Workflow;
  const connectors = [
    ...new Set(
      recap.steps.flatMap((step) => {
        return step.connectors ?? [];
      }),
    ),
  ];
  const steps = recap.steps.map((step, index) => {
    return { ...step, number: index + 1 };
  });
  const interactive = source !== "shared";
  const title = (
    <>
      <span
        className={cn(
          "flex size-10 shrink-0 items-center justify-center rounded-xl",
          Icon === TrendingUp || Icon === Zap
            ? "bg-orange-500/10 text-orange-600 dark:text-orange-400"
            : "bg-teal-500/10 text-teal-700 dark:text-teal-400",
        )}
      >
        <Icon size={21} aria-hidden />
      </span>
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
          className="flex items-center gap-3 text-foreground no-underline hover:text-primary"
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
            return (
              <RecapConnector
                key={slug}
                slug={slug}
                compact={false}
                interactive={interactive}
              />
            );
          })}
        </div>
      )}
      <ol className="m-0 flex list-none flex-col gap-4 p-0">
        {steps.map((step) => {
          return (
            <li key={step.number} className="flex gap-2.5">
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
                    return (
                      <RecapConnector
                        key={slug}
                        slug={slug}
                        compact
                        interactive={interactive}
                      />
                    );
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
      {recap.outputs.length > 0 && (
        <div className="flex flex-wrap gap-1.5 border-t border-border pt-3.5">
          {[...new Set(recap.outputs)].map((output) => {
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
      )}
    </ChatCard>
  );
}
