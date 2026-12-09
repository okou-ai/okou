import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Check, Plug } from "lucide-react";
import { Button, cn } from "@okouai/ui";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import { connectorCatalogStatusBySlug } from "../../signals/external/connectors.ts";
import type { ComposerSignals } from "../../signals/okou-page/composer-signals.ts";
import { ConnectorIcon } from "./components/settings/connector-icons.tsx";
import {
  actionsForQuickTool,
  QUICK_ACTION_TOOLS,
  sortQuickActionTools,
  type QuickAction,
  type QuickActionTool,
} from "./quick-actions-catalog.ts";

import {
  noQuickActionData$,
  revealQuickActionTool$,
} from "../../signals/okou-page/composer-quick-actions.ts";
import { RailViewport } from "./rail-viewport.tsx";
import { RailPager } from "./rail-pager.tsx";
import { RAIL_ROOT_CLASS } from "./rail-boundary.ts";

const quickActionCatalog$ = connectorCatalogStatusBySlug(QUICK_ACTION_TOOLS);

export function useQuickActions(composer: ComposerSignals, enabled: boolean) {
  const { t } = useTranslation();
  const copy = t(
    ($) => {
      return $.chat.capabilityHome.quickActions.catalog;
    },
    { returnObjects: true },
  );
  const status = useLastResolved(
    enabled ? quickActionCatalog$ : noQuickActionData$,
  );
  const accounts = useLastResolved(
    enabled ? composer.connector.resources.connected$ : noQuickActionData$,
  );
  const signals = composer.connectorCompletion.quickActions;
  const requested = useGet(signals.selected$);
  const selectTool = useSet(signals.selectTool$);
  const prepare = useSet(signals.prepare$);
  const connect = useSet(signals.connect$);
  const connected = new Set(
    accounts?.builtinConnectors.map(({ slug }) => {
      return slug;
    }),
  );
  const tools = sortQuickActionTools(connected).filter((slug) => {
    return status?.has(slug);
  });
  const selected =
    tools.find((tool) => {
      return tool === requested;
    }) ?? tools[0];
  return {
    copy,
    tools,
    selected,
    connected,
    selectTool,
    signals,
    ready: Boolean(accounts),
    icon: (slug: ConnectorSlug) => {
      return status?.get(slug)?.icon;
    },
    canPrepare: (action: QuickAction) => {
      return (
        Boolean(accounts) &&
        action.tools.every((tool) => {
          return status?.has(tool);
        })
      );
    },
    prepare: (action: QuickAction, showFeedback = false) => {
      if (!accounts) {
        return;
      }
      const missing = action.tools.flatMap((tool) => {
        const item = status?.get(tool);
        return item && !connected.has(tool) ? [item] : [];
      });
      if (
        action.tools.some((tool) => {
          return !status?.has(tool);
        })
      ) {
        return;
      }
      prepare(action.prompt, missing, showFeedback ? action.id : undefined);
    },
    connect: (tool: QuickActionTool) => {
      const item = status?.get(tool);
      if (item) {
        connect(item);
      }
    },
  };
}
type QuickActionsModel = ReturnType<typeof useQuickActions>;

export function QuickActionsToolbar({
  model,
}: {
  readonly model: QuickActionsModel;
}) {
  const { t } = useTranslation();
  const reveal = useSet(revealQuickActionTool$);
  return (
    <div
      className={cn(RAIL_ROOT_CLASS, "flex-1")}
      data-rail-root=""
      role="group"
      aria-label={t(($) => {
        return $.chat.capabilityHome.quickActions.tools;
      })}
    >
      <RailViewport
        data-rail="quick-actions"
        contentRevision={JSON.stringify([
          model.selected,
          model.tools,
          [...model.connected],
        ])}
        className="overflow-x-auto [scrollbar-width:none]"
      >
        <div
          data-rail-track=""
          className="flex w-max items-center gap-0.5 p-0.5"
        >
          {model.tools.map((tool) => {
            const { name } = model.copy.tools[tool];
            const active = tool === model.selected;
            const connected = model.connected.has(tool);
            return (
              <Button
                key={tool}
                ref={active ? reveal : undefined}
                type="button"
                variant="quiet"
                size="sm"
                title={name}
                aria-label={name}
                aria-pressed={active}
                className={cn(
                  "h-8 shrink-0 gap-1.5 rounded-lg px-2",
                  active && "bg-card text-foreground shadow-xs",
                )}
                onClick={() => {
                  return model.selectTool(tool);
                }}
              >
                <ConnectorIcon
                  icon={model.icon(tool)}
                  size={16}
                  loading="eager"
                />
                {(active || connected) && name}
              </Button>
            );
          })}
        </div>
      </RailViewport>
      <RailPager
        side="back"
        className="left-0"
        surfaceClassName="bg-card"
        label={t(($) => {
          return $.chat.capabilityHome.quickActions.scrollLeft;
        })}
      />
      <RailPager
        side="forward"
        className="right-0"
        surfaceClassName="bg-card"
        label={t(($) => {
          return $.chat.capabilityHome.quickActions.scrollRight;
        })}
      />
    </div>
  );
}

export function QuickActionsBody({
  model,
  tool,
}: {
  readonly model: QuickActionsModel;
  readonly tool: QuickActionTool;
}) {
  const { t } = useTranslation();
  const inserted = useGet(model.signals.feedback$);
  const clearFeedbackRef = useSet(model.signals.clearFeedbackRef$);
  const copy = model.copy.tools[tool];
  const connected = model.connected.has(tool);
  const groups = [
    [
      "look",
      t(($) => {
        return $.chat.capabilityHome.quickActions.explore;
      }),
    ],
    [
      "do",
      t(($) => {
        return $.chat.capabilityHome.quickActions.do;
      }),
    ],
    [
      "auto",
      t(($) => {
        return $.chat.capabilityHome.quickActions.automate;
      }),
    ],
  ] as const;
  return (
    <div className="space-y-3">
      <div className="flex min-h-8 min-w-0 items-center gap-2">
        <p className="min-w-0 flex-1 text-sm text-muted-foreground">
          {connected ? copy.intro : copy.pitch}
        </p>
        {!connected && (
          <Button
            type="button"
            variant="outline"
            size="sm"
            className="shrink-0 border-border"
            disabled={!model.ready}
            onClick={() => {
              return model.connect(tool);
            }}
          >
            <Plug className="size-3.5" aria-hidden />
            {t(($) => {
              return $.chat.capabilityHome.quickActions.connect;
            })}
          </Button>
        )}
      </div>
      {groups.map(([group, heading]) => {
        const actions = actionsForQuickTool(tool, group, model.copy);
        if (!actions.length) {
          return null;
        }
        return (
          <section key={group} className="space-y-2" aria-label={heading}>
            <h3 className="text-xs font-medium text-muted-foreground">
              {heading}
            </h3>
            <div className="flex flex-wrap gap-2">
              {actions.map((action) => {
                const added = inserted?.id === action.id;
                const Icon = action.Icon;
                return (
                  <Button
                    key={action.id}
                    type="button"
                    variant="outline"
                    size="sm"
                    disabled={!model.canPrepare(action)}
                    className="h-auto min-h-9 max-w-full rounded-xl border-border px-2.5 py-1.5 text-left whitespace-normal"
                    onClick={() => {
                      return model.prepare(action, true);
                    }}
                  >
                    {added ? (
                      <span
                        key={inserted.version}
                        className="shrink-0"
                        ref={clearFeedbackRef}
                      >
                        <Check
                          className="size-4 text-muted-foreground"
                          aria-hidden
                        />
                      </span>
                    ) : (
                      <Icon
                        className="size-4 shrink-0 text-muted-foreground"
                        aria-hidden
                      />
                    )}
                    <span className="min-w-0">{action.title}</span>
                    {action.tools
                      .filter((slug) => {
                        return slug !== tool;
                      })
                      .map((slug) => {
                        return (
                          <span
                            key={slug}
                            title={model.copy.tools[slug].name}
                            className={cn(
                              "inline-flex shrink-0",
                              !model.connected.has(slug) && "opacity-50",
                            )}
                          >
                            <ConnectorIcon icon={model.icon(slug)} size={13} />
                          </span>
                        );
                      })}
                  </Button>
                );
              })}
            </div>
          </section>
        );
      })}
    </div>
  );
}
