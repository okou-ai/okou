import type { ReactNode } from "react";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import type { WorkflowSummary } from "@okouai/api-contracts/contracts/workflows";
import { ArrowUpDown, Download, Filter } from "lucide-react";
import {
  surfaceVariants,
  Badge,
  Button,
  cn,
  Skeleton,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuGroup,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from "@okouai/ui";
import { useTranslation } from "react-i18next";
import { SearchField } from "../okou-page/search-field.tsx";

import { i18n } from "../../i18n/index.ts";
import { workflowAsSkills$ } from "../../signals/external/feature-switch.ts";
import { desktopWorkspaceMode$ } from "../../signals/okou-page/workspace-sidebar-mode.ts";
import { brandName$ } from "../../signals/branding.ts";
import { ROUTES } from "../../signals/route-paths.ts";
import {
  retryWorkflowDirectory$,
  allVisibleWorkflows$,
  allWorkflowAutomationEntries$,
  setWorkflowFilter$,
  setWorkflowAutomationFilter$,
  clearWorkflowFilters$,
  workflowAutomationFilter$,
  setWorkflowSortMode$,
  setWorkflowSearchQuery$,
  workflowFilter$,
  workflowSortMode$,
  workflowSearchQuery$,
  type WorkflowFilter,
  type WorkflowAutomationFilter,
  type WorkflowSortMode,
  type WorkflowAutomationEntry,
} from "../../signals/workflows-page/workflows-signals.ts";
import { prepareWorkflowDetail$ } from "../../signals/workflows-page/workflow-detail-actions.ts";
import { Link } from "../router/link.tsx";
import { emptyWorkflowImg } from "../okou-page/platform-assets.ts";
import { SIDEBAR_INSET_CLASS } from "../okou-page/sidebar-surface.ts";
import { workflowTitle } from "./workflow-shared.tsx";
import { skillImportDialogOpen$ } from "../../signals/skill-import/skill-import-dialog.ts";
import { SkillImportDialog } from "../skill-import/skill-import-dialog.tsx";
import {
  type WorkflowAutomationEntryMap,
  workflowAutomationEntryMap,
  WorkflowTooltip,
  VisibilityIcon,
  ConnectorCell,
  WorkflowRowIcon,
  useImportSkills,
  WorkflowsHeaderActions,
} from "./workflow-list-shared.tsx";
import { PageScrollArea } from "../components/page-scroll-area.tsx";
import {
  PAGE_TOOLBAR_LABEL_CLASS,
  PAGE_TOOLBAR_TRIGGER_CLASS,
} from "../components/page-toolbar.ts";

function WorkflowRow({
  workflow,
  entries,
}: {
  readonly workflow: WorkflowSummary;
  readonly entries: readonly WorkflowAutomationEntry[] | null;
}) {
  const title = workflowTitle(workflow);
  const prepareDetail = useSet(prepareWorkflowDetail$);
  return (
    <article className="flex min-h-16 flex-wrap items-center gap-x-3 gap-y-2 rounded-surface-compact px-3 py-3 text-left text-foreground transition-colors hover:bg-state-hover @xl:flex-nowrap">
      <WorkflowTooltip workflow={workflow}>
        <Link
          data-directory-item=""
          beforeNavigate={prepareDetail}
          pathname={ROUTES.workflowDetailAutomations}
          options={{ pathParams: { workflowId: workflow.id } }}
          aria-label={i18n.t(
            ($) => {
              return $.workflows.list.open;
            },
            { title },
          )}
          className="flex min-w-0 flex-1 basis-full items-center gap-3 rounded-md focus-visible:outline focus-visible:outline-2 focus-visible:outline-ring @xl:basis-auto"
        >
          <WorkflowRowIcon entries={entries ?? []} />
          <span className="flex min-w-0 flex-1 flex-col gap-0.5">
            {/* A narrow list keeps the name whole and drops its badge below. */}
            <span className="flex min-w-0 flex-wrap items-center gap-x-2 gap-y-1 @xl:flex-nowrap">
              <span className="min-w-0 max-w-full truncate text-sm font-medium">
                {title}
              </span>
              {workflow.shadowedBy ? (
                <Badge className="shrink-0 py-0 text-xs text-muted-foreground">
                  {i18n.t(($) => {
                    return $.workflows.workspace.overridden;
                  })}
                </Badge>
              ) : null}
              {workflow.importSource ? (
                <Badge className="shrink-0 py-0 text-xs text-muted-foreground">
                  {workflow.importSource === "codex"
                    ? i18n.t(($) => {
                        return $.workflows.skillImport.source.codex;
                      })
                    : i18n.t(($) => {
                        return $.workflows.skillImport.source.claudeCode;
                      })}
                </Badge>
              ) : null}
            </span>
            {!workflow.shadowedBy ? (
              <span className="truncate text-[13px] text-muted-foreground">
                {i18n.t(
                  ($) => {
                    return $.workflows.workspace.usedFor;
                  },
                  { name: workflow.name },
                )}
              </span>
            ) : null}
          </span>
        </Link>
      </WorkflowTooltip>
      <div className="ml-8 flex min-w-0 items-center gap-3 @xl:ml-auto @xl:max-w-[45%] @xl:shrink-0">
        {entries && <ConnectorCell entries={entries} />}
        <VisibilityIcon workflow={workflow} />
      </div>
    </article>
  );
}

function applyWorkflowFilters(
  workflows: readonly WorkflowSummary[],
  entriesByWorkflowId: WorkflowAutomationEntryMap | null,
  filter: WorkflowFilter,
  automationFilter: WorkflowAutomationFilter,
  searchQuery: string,
): readonly WorkflowSummary[] {
  const query = searchQuery.trim().toLocaleLowerCase(i18n.resolvedLanguage);
  return workflows.filter((workflow) => {
    if (
      query &&
      ![
        workflowTitle(workflow),
        workflow.name,
        `/${workflow.name}`,
        workflow.description,
      ].some((value) => {
        return value?.toLocaleLowerCase(i18n.resolvedLanguage).includes(query);
      })
    ) {
      return false;
    }
    const automated = entriesByWorkflowId?.has(workflow.id);
    if (automationFilter === "automated" && !automated) {
      return false;
    }
    if (automationFilter === "without" && automated) {
      return false;
    }
    switch (filter) {
      case "private": {
        return workflow.visibility === "private";
      }
      case "public": {
        return workflow.visibility === "public";
      }
      default: {
        return true;
      }
    }
  });
}

function WorkflowRowDivider() {
  return <div className="mx-3 border-t border-t-divider" />;
}

function WorkflowRowList({
  workflows,
  entriesByWorkflowId,
}: {
  readonly workflows: readonly WorkflowSummary[];
  readonly entriesByWorkflowId: WorkflowAutomationEntryMap | null;
}) {
  return (
    <div className={surfaceVariants({ className: "overflow-hidden p-2" })}>
      {workflows.map((workflow, index) => {
        return (
          <div key={workflow.id}>
            {index > 0 ? <WorkflowRowDivider /> : null}
            <WorkflowRow
              workflow={workflow}
              entries={
                entriesByWorkflowId
                  ? (entriesByWorkflowId.get(workflow.id) ?? [])
                  : null
              }
            />
          </div>
        );
      })}
    </div>
  );
}

function WorkflowListPanel({
  workflows,
  loading,
  emptyDescription,
  emptyTitle,
  emptyAction,
  automationEntriesByWorkflowId,
}: {
  readonly workflows: readonly WorkflowSummary[] | null;
  readonly loading: boolean;
  readonly emptyDescription: string;
  readonly emptyTitle: string;
  /** Offered under the description when the list is empty. */
  readonly emptyAction: ReactNode;
  readonly automationEntriesByWorkflowId: WorkflowAutomationEntryMap | null;
}) {
  return (
    <section className="@container">
      {loading ? (
        <WorkflowIndexSkeleton />
      ) : workflows && workflows.length > 0 ? (
        <WorkflowRowList
          workflows={workflows}
          entriesByWorkflowId={automationEntriesByWorkflowId}
        />
      ) : (
        <div
          className={surfaceVariants({
            className:
              "flex min-h-[20rem] flex-col items-center justify-center px-6 text-center",
          })}
        >
          <img
            src={emptyWorkflowImg}
            alt=""
            className="h-24 w-36 object-contain"
          />
          <p className="mt-3 text-sm font-medium text-foreground">
            {emptyTitle}
          </p>
          <p className="mt-1 text-[13px] text-muted-foreground">
            {emptyDescription}
          </p>
          {emptyAction}
        </div>
      )}
    </section>
  );
}

function MenuRadioSection<T extends string>({
  label,
  value,
  options,
  onChange,
  closeOnClick,
}: {
  readonly label: string;
  readonly value: T;
  readonly options: readonly { readonly value: T; readonly label: string }[];
  readonly onChange: (value: T) => void;
  readonly closeOnClick: boolean;
}) {
  return (
    <DropdownMenuGroup>
      <DropdownMenuLabel>{label}</DropdownMenuLabel>
      <DropdownMenuRadioGroup value={value} onValueChange={onChange}>
        {options.map((option) => {
          return (
            <DropdownMenuRadioItem
              key={option.value}
              value={option.value}
              closeOnClick={closeOnClick}
              className="gap-4"
            >
              {option.label}
              <DropdownMenuRadioItemIndicator />
            </DropdownMenuRadioItem>
          );
        })}
      </DropdownMenuRadioGroup>
    </DropdownMenuGroup>
  );
}

function FilterDropdown() {
  const { t } = useTranslation();
  const filter = useGet(workflowFilter$);
  const automationFilter = useGet(workflowAutomationFilter$);
  const setFilter = useSet(setWorkflowFilter$);
  const setAutomationFilter = useSet(setWorkflowAutomationFilter$);
  const clearFilters = useSet(clearWorkflowFilters$);
  const count = Number(filter !== "all") + Number(automationFilter !== "all");
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            type="button"
            variant="neutral"
            className={PAGE_TOOLBAR_TRIGGER_CLASS}
            aria-label={t(($) => {
              return $.workflows.list.filter;
            })}
          />
        }
      >
        <Filter size={16} aria-hidden />
        <span className={PAGE_TOOLBAR_LABEL_CLASS}>
          {t(($) => {
            return $.workflows.list.filters;
          })}
        </span>
        {count > 0 ? (
          <span className="flex h-5 min-w-5 items-center justify-center rounded-md bg-nested-fill px-1 text-xs font-medium tabular-nums">
            {count}
          </span>
        ) : null}
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-56">
        <MenuRadioSection
          label={t(($) => {
            return $.workflows.list.visibility;
          })}
          value={filter}
          onChange={setFilter}
          closeOnClick={false}
          options={[
            {
              value: "all",
              label: t(($) => {
                return $.workflows.list.all;
              }),
            },
            {
              value: "private",
              label: t(($) => {
                return $.workflows.common.private;
              }),
            },
            {
              value: "public",
              label: t(($) => {
                return $.workflows.list.workspaceShared;
              }),
            },
          ]}
        />
        <DropdownMenuSeparator />
        <MenuRadioSection
          label={t(($) => {
            return $.workflows.list.automations;
          })}
          value={automationFilter}
          onChange={setAutomationFilter}
          closeOnClick={false}
          options={[
            {
              value: "all",
              label: t(($) => {
                return $.workflows.list.all;
              }),
            },
            {
              value: "automated",
              label: t(($) => {
                return $.workflows.list.withAutomations;
              }),
            },
            {
              value: "without",
              label: t(($) => {
                return $.workflows.list.withoutAutomations;
              }),
            },
          ]}
        />
        <DropdownMenuSeparator />
        {/* Always present so the menu keeps its height while choices stay open. */}
        <DropdownMenuItem
          disabled={count === 0}
          onClick={clearFilters}
          className="text-muted-foreground"
        >
          {t(($) => {
            return $.workflows.list.clearFilters;
          })}
        </DropdownMenuItem>
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function sortOptions(): readonly {
  readonly value: WorkflowSortMode;
  readonly label: string;
}[] {
  return [
    {
      value: "created",
      label: i18n.t(($) => {
        return $.workflows.list.sort.created;
      }),
    },
    {
      value: "alphabetical",
      label: i18n.t(($) => {
        return $.workflows.list.sort.alphabetical;
      }),
    },
    {
      value: "next-run",
      label: i18n.t(($) => {
        return $.workflows.list.sort.nextRun;
      }),
    },
  ];
}

function SortDropdown({
  value,
  onChange,
}: {
  readonly value: WorkflowSortMode;
  readonly onChange: (value: WorkflowSortMode) => void;
}) {
  const options = sortOptions();
  const current = options.find((option) => {
    return option.value === value;
  });
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        render={
          <Button
            type="button"
            variant="neutral"
            className={PAGE_TOOLBAR_TRIGGER_CLASS}
            aria-label={i18n.t(($) => {
              return $.workflows.list.sort.label;
            })}
          />
        }
      >
        <ArrowUpDown size={16} aria-hidden />
        <span className={PAGE_TOOLBAR_LABEL_CLASS}>
          {current?.label ??
            i18n.t(($) => {
              return $.workflows.list.sort.label;
            })}
        </span>
      </DropdownMenuTrigger>
      <DropdownMenuContent align="end" className="w-48">
        <MenuRadioSection
          label={i18n.t(($) => {
            return $.workflows.list.sort.heading;
          })}
          value={value}
          onChange={onChange}
          closeOnClick
          options={options}
        />
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

function nextWorkflowRun(entries: readonly WorkflowAutomationEntry[]): number {
  return entries.reduce((next, { automation }) => {
    if (
      automation.kind !== "schedule" ||
      !automation.enabled ||
      !automation.nextRunAt
    ) {
      return next;
    }
    return Math.min(next, Date.parse(automation.nextRunAt));
  }, Number.POSITIVE_INFINITY);
}

function useDirectoryLabels() {
  const { t } = useTranslation();
  const sidebar = useGet(desktopWorkspaceMode$);
  if (sidebar) {
    const title = t(($) => {
      return $.appShell.sidebar.workspace.skills;
    });
    return { title, heading: title };
  }
  return {
    title: t(($) => {
      return $.workflows.common.workflows;
    }),
    heading: t(($) => {
      return $.workflows.list.title;
    }),
  };
}

function WorkflowFilterBar({
  sortMode,
  searchId,
}: {
  readonly sortMode: WorkflowSortMode;
  readonly searchId?: string;
}) {
  const { t } = useTranslation();
  const setSortMode = useSet(setWorkflowSortMode$);
  const labels = useDirectoryLabels();
  const searchQuery = useGet(workflowSearchQuery$);
  const setSearchQuery = useSet(setWorkflowSearchQuery$);
  const searchLabel = t(($) => {
    return $.workflows.list.search;
  });

  return (
    <div
      role="group"
      aria-label={labels.title}
      className="@container flex items-center gap-2"
    >
      <SearchField
        id={searchId}
        type="search"
        className="flex-1 @[520px]:max-w-sm"
        value={searchQuery}
        label={searchLabel}
        clearLabel={t(($) => {
          return $.workflows.list.clearSearch;
        })}
        onChange={setSearchQuery}
      />
      <div className="ml-auto flex shrink-0 items-center gap-2">
        <FilterDropdown />
        <SortDropdown value={sortMode} onChange={setSortMode} />
      </div>
    </div>
  );
}

function WorkflowEmptyAction({
  onImportSkills,
  searching,
  filtered,
}: {
  readonly onImportSkills: () => void;
  readonly searching: boolean;
  readonly filtered: boolean;
}) {
  const { t } = useTranslation();
  const setSearchQuery = useSet(setWorkflowSearchQuery$);
  const clearFilters = useSet(clearWorkflowFilters$);
  return searching || filtered ? (
    <Button
      type="button"
      variant="neutral"
      size="sm"
      className="mt-4"
      onClick={() => {
        if (searching) {
          setSearchQuery("");
        } else {
          clearFilters();
        }
      }}
    >
      {t(($) => {
        return searching
          ? $.workflows.list.clearSearch
          : $.workflows.list.clearFilters;
      })}
    </Button>
  ) : (
    <Button
      type="button"
      variant="neutral"
      size="sm"
      // The sidebar is narrower than this label, which wraps there.
      className="mt-4 h-auto min-h-8 max-w-full whitespace-normal py-1"
      onClick={onImportSkills}
    >
      <Download size={16} />
      {t(($) => {
        return $.workflows.skillImport.emptyAction;
      })}
    </Button>
  );
}

function DirectoryDescription({
  introduceSkills,
}: {
  readonly introduceSkills: boolean;
}) {
  const { t } = useTranslation();
  const asSkills = useGet(workflowAsSkills$);
  return asSkills && introduceSkills
    ? t(($) => {
        return $.workflows.list.skillsIntroduction;
      })
    : t(($) => {
        return $.workflows.list.directoryDescription;
      });
}

function WorkflowList() {
  const { t } = useTranslation();
  const filter = useGet(workflowFilter$);
  const automationFilter = useGet(workflowAutomationFilter$);
  const filtered = filter !== "all" || automationFilter !== "all";
  const sortMode = useGet(workflowSortMode$);
  const searchQuery = useGet(workflowSearchQuery$);
  const searching = searchQuery.trim().length > 0;

  const retry = useSet(retryWorkflowDirectory$);
  const workflowsLoadable = useLastLoadable(allVisibleWorkflows$);
  const automationEntriesLoadable = useLastLoadable(
    allWorkflowAutomationEntries$,
  );
  const importSkills = useImportSkills();
  const workflowsFailed = workflowsLoadable.state === "hasError";
  const automationsFailed = automationEntriesLoadable.state === "hasError";
  const error =
    workflowsFailed || automationsFailed ? (
      <div
        role="alert"
        className="flex items-center justify-between gap-3 px-3 py-6 text-sm text-muted-foreground"
      >
        {t(($) => {
          return workflowsFailed
            ? $.appShell.sidebar.workspace.unavailable
            : $.chat.automations.loadFailed;
        })}
        <Button
          variant="outline"
          size="sm"
          onClick={() => {
            retry({
              workflows: workflowsFailed,
              automations: automationsFailed,
            });
          }}
        >
          {t(($) => {
            return $.chat.workspace.retry;
          })}
        </Button>
      </div>
    ) : null;
  if (
    workflowsFailed ||
    (automationsFailed &&
      (automationFilter !== "all" || sortMode === "next-run"))
  ) {
    return error;
  }
  const loading =
    workflowsLoadable.state === "loading" ||
    automationEntriesLoadable.state === "loading";
  const workflows =
    workflowsLoadable.state === "hasData" ? workflowsLoadable.data : null;
  const automationEntriesByWorkflowId =
    automationEntriesLoadable.state === "hasData"
      ? workflowAutomationEntryMap(automationEntriesLoadable.data)
      : null;
  const filteredWorkflows = workflows
    ? [
        ...applyWorkflowFilters(
          workflows,
          automationEntriesByWorkflowId,
          filter,
          automationFilter,
          searchQuery,
        ),
      ].sort((a, b) => {
        const alphabetical = workflowTitle(a).localeCompare(
          workflowTitle(b),
          i18n.resolvedLanguage,
        );
        if (sortMode === "created") {
          return (
            Date.parse(b.createdAt) - Date.parse(a.createdAt) || alphabetical
          );
        }
        if (sortMode === "next-run" && automationEntriesByWorkflowId) {
          const aNext = nextWorkflowRun(
            automationEntriesByWorkflowId.get(a.id) ?? [],
          );
          const bNext = nextWorkflowRun(
            automationEntriesByWorkflowId.get(b.id) ?? [],
          );
          return aNext === bNext ? alphabetical : aNext < bNext ? -1 : 1;
        }
        return alphabetical;
      })
    : null;

  return (
    <>
      {error}
      <WorkflowListPanel
        workflows={filteredWorkflows}
        loading={loading}
        emptyTitle={t(($) => {
          return searching || filtered
            ? $.workflows.list.noResults
            : $.workflows.list.noWorkflows;
        })}
        emptyDescription={
          searching || filtered
            ? t(($) => {
                return $.workflows.list.empty.search;
              })
            : t(($) => {
                return $.workflows.list.empty.all;
              })
        }
        emptyAction={
          <WorkflowEmptyAction
            onImportSkills={importSkills}
            searching={searching}
            filtered={filtered}
          />
        }
        automationEntriesByWorkflowId={automationEntriesByWorkflowId}
      />
    </>
  );
}

export function WorkflowSidebar() {
  const importSkills = useImportSkills();
  const sortMode = useGet(workflowSortMode$);
  return (
    <>
      <div
        className={cn(SIDEBAR_INSET_CLASS, "flex shrink-0 flex-col gap-2 pb-2")}
      >
        <WorkflowFilterBar
          sortMode={sortMode}
          searchId="workspace-directory-search"
        />
        <WorkflowsHeaderActions onImportSkills={importSkills} />
      </div>
      <PageScrollArea className="px-2 pb-2">
        <WorkflowList />
      </PageScrollArea>
    </>
  );
}

/** The list inside Settings, whose dialog supplies the title and scrolling. */
export function SkillsSection() {
  const importSkills = useImportSkills();
  const sortMode = useGet(workflowSortMode$);
  const importing = useGet(skillImportDialogOpen$);
  return (
    <div className="flex flex-col gap-5">
      <div className="flex flex-wrap items-center gap-2">
        <div className="min-w-0 flex-[1_1_20rem]">
          <WorkflowFilterBar sortMode={sortMode} />
        </div>
        <WorkflowsHeaderActions onImportSkills={importSkills} />
      </div>
      <WorkflowList />
      {importing ? <SkillImportDialog inSettings /> : null}
    </div>
  );
}

export function WorkflowDirectoryPage({
  introduceSkills,
}: {
  readonly introduceSkills: boolean;
}) {
  const brandName = useGet(brandName$);
  const labels = useDirectoryLabels();
  const sortMode = useGet(workflowSortMode$);
  const importSkills = useImportSkills();
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <title>{`${labels.title} | ${brandName}`}</title>
      <main className="flex min-h-0 flex-1 flex-col">
        {/* The header and the filter bar stand above the scroll region, so the
          search and filters stay in reach of a long list without pinning a
          painted strip over the workspace canvas. */}
        <div className="shrink-0 px-4 pt-3 sm:px-6 md:pt-10 mac-window:[app-region:drag] mac-control:[app-region:no-drag]">
          <div className="mx-auto flex max-w-[900px] flex-col gap-5">
            <header className="flex flex-wrap items-start justify-between gap-3">
              {/* Title and description share a column so the description wraps
                before it reaches the actions; the column wraps above the
                actions when there is no room for both. */}
              <div className="hidden min-w-0 flex-[1_1_16rem] flex-col gap-2 md:flex">
                <h1 className="text-lg font-semibold tracking-tight text-foreground">
                  {labels.heading}
                </h1>
                <p className="text-sm leading-relaxed text-muted-foreground">
                  <DirectoryDescription introduceSkills={introduceSkills} />
                </p>
              </div>
              {/* h-9 actions sit 4px above the 28px title line so both share a
                vertical center. */}
              <div className="max-w-full md:-mt-1">
                <WorkflowsHeaderActions onImportSkills={importSkills} />
              </div>
            </header>
            <WorkflowFilterBar
              sortMode={sortMode}
              searchId="workspace-directory-search"
            />
          </div>
        </div>
        <PageScrollArea className="px-4 pb-safe-or-8 pt-5 sm:px-6">
          <div className="mx-auto max-w-[900px]">
            <WorkflowList />
          </div>
        </PageScrollArea>
      </main>
    </div>
  );
}

function WorkflowIndexSkeleton() {
  return (
    <div
      className={surfaceVariants({ className: "overflow-hidden p-2" })}
      data-testid="workflows-loading"
    >
      {[0, 1, 2, 3].map((rowIndex) => {
        return (
          <div key={rowIndex}>
            {rowIndex > 0 ? <WorkflowRowDivider /> : null}
            <div className="flex min-h-16 items-center gap-3 px-3 py-3">
              <Skeleton className="size-5 shrink-0 rounded-md" />
              <div className="flex min-w-0 flex-1 flex-col gap-2">
                <Skeleton className="h-3.5 w-40 max-w-full" />
                <Skeleton className="h-3 w-56 max-w-full" />
              </div>
              <Skeleton className="ml-auto h-6 w-20 rounded-full" />
              <Skeleton className="size-4 rounded-md" />
            </div>
          </div>
        );
      })}
    </div>
  );
}
