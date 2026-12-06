import { useGet, useSet } from "ccstate-react";
import { ChevronRight } from "lucide-react";
import {
  Input,
  Table,
  TableBody,
  TableCell,
  TableHead,
  TableHeader,
  TableRow,
  cn,
} from "@okouai/ui";
import type {
  RunContextResponse,
  RunContextStorageMount,
  RunContextStorageMountKind,
  RunContextStorageMountOutcome,
} from "@okouai/api-contracts/contracts/run-routes";
import { useTranslation } from "react-i18next";
import {
  contextSkillsUiByRunId$,
  setContextSkillsFilter$,
  toggleContextSkillsExpanded$,
} from "../../../signals/okou-page/context-mounts-ui.ts";

export function SectionHeader({ title }: { title: string }) {
  return (
    <h3 className="text-sm font-semibold text-foreground mb-2">{title}</h3>
  );
}

function CodeBlock({ value }: { value: string }) {
  return (
    <pre className="rounded-md border bg-muted/50 p-3 text-xs leading-relaxed overflow-auto max-h-80 whitespace-pre-wrap break-words">
      {value}
    </pre>
  );
}

export function KeyValueTable({
  data,
  keyLabel,
  valueLabel,
}: {
  data: Record<string, string>;
  keyLabel?: string;
  valueLabel?: string;
}) {
  const { t } = useTranslation();
  const entries = Object.entries(data);
  if (entries.length === 0) {
    return (
      <p className="text-sm text-muted-foreground">
        {t(($) => {
          return $.activity.context.none;
        })}
      </p>
    );
  }
  return (
    <Table>
      <TableHeader>
        <TableRow>
          <TableHead className="w-1/3">
            {keyLabel ??
              t(($) => {
                return $.activity.context.name;
              })}
          </TableHead>
          <TableHead>
            {valueLabel ??
              t(($) => {
                return $.activity.context.value;
              })}
          </TableHead>
        </TableRow>
      </TableHeader>
      <TableBody>
        {entries.map(([key, value]) => {
          return (
            <TableRow key={key}>
              <TableCell className="font-mono text-xs">{key}</TableCell>
              <TableCell className="font-mono text-xs break-all">
                {value}
              </TableCell>
            </TableRow>
          );
        })}
      </TableBody>
    </Table>
  );
}

function primaryKindOrder(
  kind: Exclude<RunContextStorageMountKind, "skill">,
): number {
  switch (kind) {
    case "memory": {
      return 0;
    }
    case "instructions": {
      return 1;
    }
    case "template": {
      return 2;
    }
  }
}

function outcomeOrder(): readonly RunContextStorageMountOutcome[] {
  return ["applied", "reused", "empty", "skipped", "failed"];
}

function useMountKindLabel() {
  const { t } = useTranslation();
  return (kind: RunContextStorageMountKind): string => {
    switch (kind) {
      case "memory": {
        return t(($) => {
          return $.activity.context.mountKind.memory;
        });
      }
      case "instructions": {
        return t(($) => {
          return $.activity.context.mountKind.instructions;
        });
      }
      case "skill": {
        return t(($) => {
          return $.activity.context.mountKind.skill;
        });
      }
      case "template": {
        return t(($) => {
          return $.activity.context.mountKind.template;
        });
      }
    }
  };
}

function useMountOutcomeLabel() {
  const { t } = useTranslation();
  return (outcome: RunContextStorageMountOutcome): string => {
    switch (outcome) {
      case "applied": {
        return t(($) => {
          return $.activity.context.mountOutcome.applied;
        });
      }
      case "reused": {
        return t(($) => {
          return $.activity.context.mountOutcome.reused;
        });
      }
      case "empty": {
        return t(($) => {
          return $.activity.context.mountOutcome.empty;
        });
      }
      case "skipped": {
        return t(($) => {
          return $.activity.context.mountOutcome.skipped;
        });
      }
      case "failed": {
        return t(($) => {
          return $.activity.context.mountOutcome.failed;
        });
      }
    }
  };
}

function outcomeBadgeClass(outcome: RunContextStorageMountOutcome): string {
  switch (outcome) {
    case "failed": {
      return "border-destructive/40 bg-destructive/10 text-destructive";
    }
    case "skipped": {
      return "border-border bg-transparent text-muted-foreground";
    }
    case "empty": {
      return "border-border bg-muted/30 text-muted-foreground";
    }
    case "reused": {
      return "border-border bg-muted/50 text-foreground";
    }
    case "applied": {
      return "border-border bg-secondary text-secondary-foreground";
    }
  }
}

function StorageTable({
  items,
  showKind,
}: {
  items: readonly RunContextStorageMount[];
  showKind: boolean;
}) {
  const { t } = useTranslation();
  const kindLabel = useMountKindLabel();
  const outcomeLabel = useMountOutcomeLabel();

  return (
    <Table className="table-fixed">
      <TableHeader>
        <TableRow>
          {showKind && (
            <TableHead className="w-28">
              {t(($) => {
                return $.activity.context.type;
              })}
            </TableHead>
          )}
          <TableHead>
            {t(($) => {
              return $.activity.context.storageName;
            })}
          </TableHead>
          <TableHead>
            {t(($) => {
              return $.activity.context.mountPath;
            })}
          </TableHead>
          <TableHead>
            {t(($) => {
              return $.activity.context.version;
            })}
          </TableHead>
          <TableHead className="w-28">
            {t(($) => {
              return $.activity.context.access;
            })}
          </TableHead>
          <TableHead className="w-28">
            {t(($) => {
              return $.activity.context.status;
            })}
          </TableHead>
        </TableRow>
      </TableHeader>
      <TableBody>
        {items.map((item) => {
          return (
            <TableRow
              key={`${item.kind}-${item.mountPath}-${item.name}-${item.version}-${item.outcome}`}
            >
              {showKind && (
                <TableCell className="text-xs">
                  <span className="inline-flex items-center rounded-md border bg-muted/50 px-2 py-0.5 text-xs">
                    {kindLabel(item.kind)}
                  </span>
                </TableCell>
              )}
              <TableCell className="font-mono text-xs break-all">
                {item.name}
              </TableCell>
              <TableCell className="font-mono text-xs break-all">
                {item.mountPath}
              </TableCell>
              <TableCell className="font-mono text-xs break-all">
                {item.version}
              </TableCell>
              <TableCell className="font-mono text-xs break-all">
                {item.writeback
                  ? t(($) => {
                      return $.activity.context.readWrite;
                    })
                  : t(($) => {
                      return $.activity.context.readOnly;
                    })}
              </TableCell>
              <TableCell className="text-xs">
                <span
                  className={cn(
                    "inline-flex items-center rounded-md border px-2 py-0.5 text-xs",
                    outcomeBadgeClass(item.outcome),
                  )}
                >
                  {outcomeLabel(item.outcome)}
                </span>
              </TableCell>
            </TableRow>
          );
        })}
      </TableBody>
    </Table>
  );
}

function SkillsMountGroup({
  runId,
  items,
}: {
  runId: string;
  items: readonly RunContextStorageMount[];
}) {
  const { t } = useTranslation();
  const outcomeLabel = useMountOutcomeLabel();
  const skillsUiByRunId = useGet(contextSkillsUiByRunId$);
  const toggleExpanded = useSet(toggleContextSkillsExpanded$);
  const setFilter = useSet(setContextSkillsFilter$);
  const ui = skillsUiByRunId[runId];
  const expanded = ui?.expanded ?? false;
  const filter = ui?.filter ?? "";
  const panelId = `storage-skills-panel-${encodeURIComponent(runId)}`;

  const outcomeCounts = outcomeOrder()
    .map((outcome) => {
      return {
        outcome,
        count: items.filter((item) => {
          return item.outcome === outcome;
        }).length,
      };
    })
    .filter(({ count }) => {
      return count > 0;
    });

  const query = filter.trim().toLowerCase();
  const filtered =
    query.length === 0
      ? items
      : items.filter((item) => {
          return (
            item.name.toLowerCase().includes(query) ||
            item.mountPath.toLowerCase().includes(query)
          );
        });

  const filterLabel = t(($) => {
    return $.activity.context.filterSkills;
  });

  return (
    <div className="rounded-md border">
      <button
        type="button"
        aria-expanded={expanded}
        aria-controls={expanded ? panelId : undefined}
        onClick={() => {
          toggleExpanded(runId);
        }}
        className="flex w-full flex-wrap items-center justify-between gap-2 rounded-md px-3 py-2 text-left text-sm font-medium text-foreground hover:bg-state-hover"
      >
        <span className="inline-flex items-center gap-2">
          <ChevronRight
            size={14}
            aria-hidden="true"
            className={cn(
              "shrink-0 transition-transform",
              expanded && "rotate-90",
            )}
          />
          <span>
            {t(
              ($) => {
                return $.activity.context.skillsCount;
              },
              { total: items.length },
            )}
          </span>
        </span>
        <span className="flex flex-wrap items-center gap-1.5">
          {outcomeCounts.map(({ outcome, count }) => {
            return (
              <span
                key={outcome}
                className={cn(
                  "inline-flex items-center rounded-md border px-2 py-0.5 text-xs font-normal",
                  outcomeBadgeClass(outcome),
                )}
              >
                {`${outcomeLabel(outcome)}: ${count}`}
              </span>
            );
          })}
        </span>
      </button>
      {expanded && (
        <div id={panelId} className="flex flex-col gap-3 border-t p-3">
          <Input
            type="search"
            value={filter}
            onChange={(event) => {
              setFilter(runId, event.target.value);
            }}
            placeholder={filterLabel}
            aria-label={filterLabel}
          />
          {filtered.length > 0 ? (
            <StorageTable items={filtered} showKind={false} />
          ) : (
            <p className="text-sm text-muted-foreground">
              {t(($) => {
                return $.activity.context.noMatchingSkills;
              })}
            </p>
          )}
        </div>
      )}
    </div>
  );
}

function CleanupPathsSection({
  paths,
}: {
  paths: readonly string[] | undefined;
}) {
  const { t } = useTranslation();
  if (!paths || paths.length === 0) {
    return null;
  }
  return (
    <section>
      <SectionHeader
        title={t(($) => {
          return $.activity.context.cleanupPaths;
        })}
      />
      <ul className="flex flex-col gap-1 rounded-md border bg-muted/50 p-3">
        {paths.map((path) => {
          return (
            <li
              key={path}
              className="font-mono text-xs break-all text-foreground"
            >
              {path}
            </li>
          );
        })}
      </ul>
    </section>
  );
}

function FeatureFlagsSection({
  flags,
}: {
  flags: Record<string, boolean> | null | undefined;
}) {
  const { t } = useTranslation();
  if (!flags || Object.keys(flags).length === 0) {
    return null;
  }
  const sorted = Object.entries(flags).sort(([, a], [, b]) => {
    return a === b ? 0 : a ? -1 : 1;
  });
  return (
    <section>
      <SectionHeader
        title={t(($) => {
          return $.activity.context.featureFlags;
        })}
      />
      <div className="flex flex-wrap gap-1.5">
        {sorted.map(([name, enabled]) => {
          return (
            <span
              key={name}
              className={`inline-flex items-center rounded-md border px-2 py-0.5 text-xs font-mono ${
                enabled
                  ? "bg-muted/50"
                  : "bg-transparent text-muted-foreground line-through"
              }`}
            >
              {name}
            </span>
          );
        })}
      </div>
    </section>
  );
}

function StorageSection({ context }: { context: RunContextResponse }) {
  const { t } = useTranslation();
  const primaryMounts = context.storageMounts
    .filter(
      (
        item,
      ): item is RunContextStorageMount & {
        kind: Exclude<RunContextStorageMountKind, "skill">;
      } => {
        return item.kind !== "skill";
      },
    )
    .sort((left, right) => {
      return primaryKindOrder(left.kind) - primaryKindOrder(right.kind);
    });
  const skillMounts = context.storageMounts.filter((item) => {
    return item.kind === "skill";
  });

  return (
    <section>
      <SectionHeader
        title={t(($) => {
          return $.activity.context.storageMounts;
        })}
      />
      {primaryMounts.length === 0 && skillMounts.length === 0 ? (
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.activity.context.none;
          })}
        </p>
      ) : (
        <div className="flex flex-col gap-3">
          {primaryMounts.length > 0 && (
            <StorageTable items={primaryMounts} showKind />
          )}
          {skillMounts.length > 0 && (
            <SkillsMountGroup runId={context.runId} items={skillMounts} />
          )}
        </div>
      )}
    </section>
  );
}

export function ContextContent({ context }: { context: RunContextResponse }) {
  const { t } = useTranslation();
  const none = t(($) => {
    return $.activity.context.none;
  });

  return (
    <div className="flex flex-col gap-6 pb-8">
      <section>
        <SectionHeader
          title={t(($) => {
            return $.activity.context.prompt;
          })}
        />
        <CodeBlock value={context.prompt} />
      </section>

      {context.appendSystemPrompt && (
        <section>
          <SectionHeader
            title={t(($) => {
              return $.activity.context.systemPrompt;
            })}
          />
          <CodeBlock value={context.appendSystemPrompt} />
        </section>
      )}

      <section>
        <SectionHeader
          title={t(($) => {
            return $.activity.context.runId;
          })}
        />
        <p className="text-sm font-mono text-muted-foreground">
          {context.runId}
        </p>
      </section>

      {context.sessionId && (
        <section>
          <SectionHeader
            title={t(($) => {
              return $.activity.context.session;
            })}
          />
          <p className="text-sm font-mono text-muted-foreground">
            {context.sessionId}
          </p>
        </section>
      )}

      {/* Feature Flags */}
      <FeatureFlagsSection flags={context.featureFlags} />

      {/* Secrets */}
      <section>
        <SectionHeader
          title={t(($) => {
            return $.activity.context.secrets;
          })}
        />
        {context.secretNames.length > 0 ? (
          <div className="flex flex-wrap gap-1.5">
            {context.secretNames.map((name) => {
              return (
                <span
                  key={name}
                  className="inline-flex items-center rounded-md border bg-muted/50 px-2 py-0.5 text-xs font-mono"
                >
                  {name}
                </span>
              );
            })}
          </div>
        ) : (
          <p className="text-sm text-muted-foreground">{none}</p>
        )}
      </section>

      {/* Variables */}
      <section>
        <SectionHeader
          title={t(($) => {
            return $.activity.context.variables;
          })}
        />
        {context.vars ? (
          <KeyValueTable data={context.vars} />
        ) : (
          <p className="text-sm text-muted-foreground">{none}</p>
        )}
      </section>

      {/* Environment Mapping */}
      <section>
        <SectionHeader
          title={t(($) => {
            return $.activity.context.environmentMapping;
          })}
        />
        <KeyValueTable data={context.environment} />
      </section>

      {/* Firewalls */}
      <section>
        <SectionHeader
          title={t(($) => {
            return $.activity.context.firewalls;
          })}
        />
        {context.firewalls.length > 0 ? (
          <CodeBlock value={JSON.stringify(context.firewalls, null, 2)} />
        ) : (
          <p className="text-sm text-muted-foreground">{none}</p>
        )}
      </section>

      {/* Network Policies */}
      {context.networkPolicies &&
        Object.keys(context.networkPolicies).length > 0 && (
          <section>
            <SectionHeader
              title={t(($) => {
                return $.activity.context.networkPolicies;
              })}
            />
            <CodeBlock
              value={JSON.stringify(context.networkPolicies, null, 2)}
            />
          </section>
        )}

      <StorageSection context={context} />
      <CleanupPathsSection paths={context.cleanupPaths} />
    </div>
  );
}
