import { NodeTunnelError } from "@okouai/core/node-tunnel/session";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { Collapsible } from "@base-ui/react/collapsible";
import { ChatPanelEmptyState } from "../okou-page/chat-panel-empty-state.tsx";
import {
  Button,
  cn,
  LoadErrorRow,
  SegmentControl,
  SegmentControlItem,
  Skeleton,
} from "@okouai/ui";
import {
  useGet,
  useLastLoadable,
  useLoadableState,
  useSet,
} from "ccstate-react";
import {
  FileDiff,
  GitBranch,
  GitCommitHorizontal,
  ChevronRight,
  LoaderCircle,
  MonitorOff,
  FolderGit2,
  Files,
  RefreshCw,
  TriangleAlert,
  FolderX,
  X,
} from "lucide-react";

import type { ReactNode } from "react";
import { MarkdownEventBody } from "../components/markdown.tsx";
import { useTranslation } from "react-i18next";
import { Link } from "../router/link.tsx";
import { ResizeSeam } from "../okou-page/resize-seam.tsx";
import { projects$ } from "../../signals/projects/projects.ts";
import { localCodingAgents$ } from "../../signals/external/feature-switch.ts";
import {
  explicitLocalTab$,
  folderKey,
  gitSummaries$,
  gitPanelReader$,
  selectLocalTab$,
  type LocalPanelTab,
  type Reader,
  type GitStatus,
  type GitStatusError,
  type GitSummary,
} from "../../signals/projects/project-git.ts";
import type { LocalAgentPanel } from "../../signals/projects/project-local-agent.ts";
import {
  LocalAgentApprovalSlot,
  LocalAgentListView,
  LocalAgentSidebarBadge,
} from "./project-local-agents.tsx";
import {
  hasChange,
  hasGitSelection$,
  gitSelection$,
  gitDetail$,
  selectGitFile$,
  type FileChoice,
  type ChangeKind,
} from "../../signals/projects/project-git-review.ts";
import {
  gitSplit$,
  resizeGitSplit$,
  keyGitSplit$,
  MIN_SPLIT,
  MAX_SPLIT,
} from "../../signals/projects/project-git-split.ts";
import { PatchPreview } from "../components/patch-preview.tsx";
import { folderBasename } from "./composer-project.tsx";

function Branch({ status }: { status: GitSummary }) {
  return (
    <>
      {status.branch ? (
        <GitBranch size={12} />
      ) : (
        <GitCommitHorizontal size={12} />
      )}
      <span className="truncate" title={status.branch ?? undefined}>
        {status.branch ?? status.oid}
      </span>
    </>
  );
}

function ChangeStats({ count, lines }: GitSummary) {
  if (!count) {
    return null;
  }
  return (
    <span className="ml-2 flex shrink-0 items-center gap-1.5">
      <FileDiff size={14} />
      {lines && (lines.additions > 0 || lines.deletions > 0) ? (
        <>
          {lines.additions > 0 && (
            <span className="text-emerald-700 dark:text-emerald-300">
              +{lines.additions}
            </span>
          )}
          {lines.deletions > 0 && (
            <span className="text-red-700 dark:text-red-300">
              −{lines.deletions}
            </span>
          )}
        </>
      ) : (
        count
      )}
    </span>
  );
}

export function ProjectGitSummary({
  project,
  list,
}: {
  project: Project;
  list: boolean;
}) {
  const summary = useGet(gitSummaries$).get(folderKey(project))?.summary;
  const localAgentsEnabled = useGet(localCodingAgents$);
  const { t } = useTranslation();
  const base = folderBasename(project.path ?? "");
  const description = `project-git-${list ? "list" : "sidebar"}-${project.id}`;
  return (
    <Link
      pathname="/projects/:projectId"
      options={{
        pathParams: { projectId: project.id },
        panel: new URLSearchParams({
          pnl_type: "local",
          pnl_projectId: project.id,
        }),
      }}
      aria-label={t(
        ($) => {
          return $.projectGit.review;
        },
        { name: project.name },
      )}
      aria-describedby={description}
      title={project.path ?? undefined}
      className={cn(
        "flex w-full min-w-0 items-center gap-2 rounded-lg px-2 text-nav-copy-muted hover:bg-state-hover hover:text-nav-copy focus-visible:ring-2 focus-visible:ring-ring [&>svg]:shrink-0",
        list ? "h-14 text-base" : "h-8 text-sm",
      )}
    >
      <span
        id={description}
        className={cn(
          "flex min-w-0 items-center gap-2 [&>svg]:shrink-0",
          summary && "font-mono",
        )}
      >
        {summary ? (
          <>
            <Branch status={summary} />
            <ChangeStats {...summary} />
          </>
        ) : (
          <span className="truncate opacity-70">{base}</span>
        )}
      </span>
      <span className="ml-auto flex shrink-0 items-center gap-1.5">
        {localAgentsEnabled && (
          <LocalAgentSidebarBadge
            connectionId={project.connectionId}
            path={project.path}
          />
        )}
        <ChevronRight className="shrink-0" size={14} />
      </span>
    </Link>
  );
}

function FileGroup({
  kind,
  label,
  files,
  choice,
}: {
  kind: ChangeKind;
  label: string;
  files: GitStatus[ChangeKind];
  choice: FileChoice | undefined;
}) {
  const index = kind === "staged" ? 0 : 1;
  const select = useSet(selectGitFile$);
  if (!files.length) {
    return null;
  }
  return (
    <Collapsible.Root data-git-group={kind} defaultOpen className="mb-2">
      <h3>
        <Collapsible.Trigger
          render={
            <Button
              variant="quiet"
              size="xs"
              className="group/git-group w-full justify-start gap-1 px-1 text-xs"
            />
          }
        >
          <ChevronRight
            aria-hidden
            className="group-aria-expanded/git-group:rotate-90"
          />
          {label}{" "}
          <span className="ml-1 font-normal tabular-nums">{files.length}</span>
        </Collapsible.Trigger>
      </h3>
      <Collapsible.Panel>
        {files.map((f) => {
          const selected = choice?.file === f.path && choice.kind === kind;
          const base = folderBasename(f.path);
          const conflict = /^(?:DD|AU|UD|UA|DU|AA|UU)$/u.test(f.xy);
          const code = conflict ? f.xy : f.xy[index];
          return (
            <Button
              key={f.path}
              aria-label={[label, f.path, code].join(" · ")}
              variant="quiet"
              size="xs"
              aria-pressed={selected}
              className="flex w-full justify-start gap-2 px-2 text-left font-mono text-xs font-normal text-foreground aria-pressed:bg-state-selected aria-pressed:hover:bg-state-selected-hover"
              onClick={() => {
                select({ file: f.path, kind, raw: false });
              }}
            >
              <span className="truncate" title={f.path}>
                {base}
              </span>
              <span
                title={f.path}
                className="min-w-0 flex-1 truncate text-muted-foreground"
              >
                {f.path.slice(0, -base.length)}
              </span>
              <span
                className={cn(
                  "shrink-0 font-medium",
                  conflict || code === "D"
                    ? "text-red-700 dark:text-red-300"
                    : code === "A" || code === "?"
                      ? "text-emerald-700 dark:text-emerald-300"
                      : "text-amber-800 dark:text-amber-300",
                )}
              >
                {code}
              </span>
            </Button>
          );
        })}
      </Collapsible.Panel>
    </Collapsible.Root>
  );
}

function FileList({ status }: { status: GitStatus }) {
  const { t } = useTranslation();
  const selection = useGet(gitSelection$);
  const choice =
    selection && hasChange(status, selection) ? selection : undefined;
  const split = useGet(gitSplit$);
  const signal = useViewSignal();
  const resize = useSet(resizeGitSplit$);
  const keyResize = useSet(keyGitSplit$);
  const groups: [ChangeKind, string][] = [
    [
      "unstaged",
      t(($) => {
        return $.projectGit.unstaged;
      }),
    ],
    [
      "untracked",
      t(($) => {
        return $.projectGit.untracked;
      }),
    ],
    [
      "staged",
      t(($) => {
        return $.projectGit.staged;
      }),
    ],
  ];
  return (
    <div className="flex min-h-0 flex-1 flex-col">
      <div
        className="min-h-0 shrink-0 overflow-y-auto px-2 pb-2"
        style={{ height: choice ? split + "%" : "100%" }}
      >
        {groups.map(([kind, label]) => {
          return (
            <FileGroup
              key={kind}
              kind={kind}
              label={label}
              files={status[kind]}
              choice={choice}
            />
          );
        })}
      </div>
      {choice && (
        <>
          <ResizeSeam
            orientation="horizontal"
            label={t(($) => {
              return $.projectGit.resize;
            })}
            valueMin={MIN_SPLIT}
            valueMax={MAX_SPLIT}
            valueNow={split}
            resizing={false}
            onPointerDown={(event) => {
              if (event.button === 0) {
                event.preventDefault();
                resize(event.currentTarget, event.pointerId, signal);
              }
            }}
            onKeyDown={(event) => {
              if (keyResize(event.key)) {
                event.preventDefault();
              }
            }}
            className="z-10"
          />
          <FileDetail choice={choice} />
        </>
      )}
    </div>
  );
}

function LoadingChanges() {
  return (
    <div aria-busy="true" className="flex flex-col gap-4 p-4">
      <Skeleton className="h-3 w-1/2" />
      <Skeleton className="h-3 w-4/5" />
      <Skeleton className="h-3 w-2/3" />
    </div>
  );
}

function CleanChanges() {
  const { t } = useTranslation();
  return (
    <div role="status" className="flex min-h-0 flex-1 overflow-y-auto">
      <ChatPanelEmptyState
        className="m-auto px-4 pb-14 pt-4"
        title={t(($) => {
          return $.projectGit.clean;
        })}
        description={t(($) => {
          return $.projectGit.cleanHint;
        })}
        image={
          <svg
            aria-hidden
            className="h-16 w-24 text-muted-foreground"
            viewBox="0 0 96 64"
            fill="none"
            stroke="currentColor"
            strokeWidth={2}
            strokeLinecap="round"
            strokeLinejoin="round"
          >
            <path
              className="opacity-30"
              d="M6 39h83M8 17h4m-2-2v4m69-8h4m-2-2v4M37 53h4m-2-2v4"
            />
            <path
              className="stroke-primary"
              d="M16 39C32 39 23 17 39 17H50C65 17 55 39 74 39"
            />
            <path d="M15 39H74" />
            <g className="fill-card">
              <circle cx="16" cy="39" r="4.5" />
              <circle cx="44" cy="39" r="4.5" />
              <circle className="stroke-primary" cx="44" cy="17" r="4.5" />
            </g>
            <circle
              className="fill-primary stroke-primary"
              cx="74"
              cy="39"
              r="11"
            />
            <path className="stroke-primary-foreground" d="m69 39 3 3 7-7" />
          </svg>
        }
      />
    </div>
  );
}

function LocalPanelTabs({
  activeTab,
  changesCount,
  localAgent,
}: {
  readonly activeTab: LocalPanelTab;
  readonly changesCount: number;
  readonly localAgent: LocalAgentPanel;
}) {
  const { t } = useTranslation();
  const agentCount = useGet(localAgent.sessionCount$);
  const selectTab = useSet(selectLocalTab$);
  return (
    <div className="shrink-0 px-3 pb-2">
      <SegmentControl
        size="xs"
        className="w-full"
        aria-label={t(($) => {
          return $.projectGit.tabsLabel;
        })}
        value={activeTab}
        onValueChange={(value: string) => {
          if (value === "changes" || value === "agents") {
            selectTab(value);
          }
        }}
      >
        <SegmentControlItem value="changes" className="flex-1 justify-center">
          {t(($) => {
            return $.projectGit.tabChanges;
          })}
          {changesCount > 0 && (
            <span className="ml-1.5 font-mono text-[11px] tabular-nums opacity-75">
              {changesCount}
            </span>
          )}
        </SegmentControlItem>
        <SegmentControlItem value="agents" className="flex-1 justify-center">
          {t(($) => {
            return $.projectGit.tabAgents;
          })}
          {agentCount > 0 && (
            <span className="ml-1.5 font-mono text-[11px] tabular-nums opacity-75">
              {agentCount}
            </span>
          )}
        </SegmentControlItem>
      </SegmentControl>
    </div>
  );
}

function ReviewChangesBody({
  status,
  ready,
}: {
  readonly status: GitStatus | GitStatusError | null;
  readonly ready: GitStatus | null;
}) {
  if (ready) {
    return ready.count ? <FileList status={ready} /> : <CleanChanges />;
  }
  if (status === null) {
    return <LoadingChanges />;
  }
  if (typeof status === "string") {
    return <ReadFailure reason={status} />;
  }
  return null;
}

function resolveInitialTab(
  result: ReturnType<typeof useLastLoadable<LocalPanelTab>>,
): LocalPanelTab | null {
  if (result.state === "hasData") {
    return result.data;
  }
  return result.state === "hasError" ? "changes" : null;
}

function resolveGitStatus(
  result: ReturnType<typeof useLastLoadable<GitStatus | GitStatusError>>,
): GitStatus | GitStatusError | null {
  if (result.state === "hasData") {
    return result.data;
  }
  if (result.state === "hasError") {
    return result.error instanceof NodeTunnelError ? "offline" : "failed";
  }
  return null;
}

function ReviewHeader({
  project,
  status,
  ready,
  loading,
  showCount,
}: {
  readonly project: Project;
  readonly status: GitStatus | GitStatusError | null;
  readonly ready: GitStatus | null;
  readonly loading: boolean;
  readonly showCount: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div
      className="flex shrink-0 items-center gap-2 px-4 py-3 text-sm"
      aria-busy={loading}
    >
      {ready && (
        <>
          <div className="flex min-w-0 max-w-1/2 items-center gap-2 font-medium [&>svg]:shrink-0">
            <Branch status={ready} />
          </div>
          {ready.branch && !ready.oid && (
            <span className="truncate text-xs text-muted-foreground">
              {t(($) => {
                return $.projectGit.noCommits;
              })}
            </span>
          )}
          <span aria-hidden className="text-muted-foreground">
            ·
          </span>
        </>
      )}
      <span
        title={project.path ?? undefined}
        className="min-w-0 flex-1 truncate text-xs text-muted-foreground"
      >
        {project.path}
      </span>
      {loading && status && (
        <LoaderCircle
          aria-hidden
          className="size-4 shrink-0 motion-safe:animate-spin"
        />
      )}
      {ready && ready.count > 0 && showCount && (
        <span className="shrink-0 text-xs text-muted-foreground">
          {t(
            ($) => {
              return $.projectGit.count;
            },
            { n: ready.count },
          )}
        </span>
      )}
    </div>
  );
}

function Review({ project, reader }: { project: Project; reader: Reader }) {
  const localAgentsEnabled = useGet(localCodingAgents$);
  const result = useLastLoadable(reader.status$);
  const loading = useLoadableState(reader.status$) === "loading";
  const explicitTab = useGet(explicitLocalTab$);
  const hasSelection = useGet(hasGitSelection$);
  const initialTab = resolveInitialTab(useLastLoadable(reader.initialTab$));
  const status = resolveGitStatus(result);
  const ready = typeof status === "object" ? status : null;
  const activeTab: LocalPanelTab | null = localAgentsEnabled
    ? (explicitTab ?? (hasSelection ? "changes" : initialTab))
    : "changes";

  return (
    <>
      <ReviewHeader
        project={project}
        status={status}
        ready={ready}
        loading={loading}
        showCount={activeTab === "changes"}
      />
      {localAgentsEnabled && (
        <>
          <LocalAgentApprovalSlot localAgent={reader.localAgent} />
          {activeTab !== null && (
            <LocalPanelTabs
              activeTab={activeTab}
              changesCount={ready?.count ?? 0}
              localAgent={reader.localAgent}
            />
          )}
        </>
      )}
      {activeTab === null ? (
        <LoadingChanges />
      ) : localAgentsEnabled && activeTab === "agents" ? (
        <LocalAgentListView
          localAgent={reader.localAgent}
          connectionId={project.connectionId}
        />
      ) : (
        <ReviewChangesBody status={status} ready={ready} />
      )}
    </>
  );
}

function ReadFailure({ reason }: { reason: GitStatusError }) {
  const { t } = useTranslation();
  const errors = {
    offline: {
      icon: MonitorOff,
      title: t(($) => {
        return $.projectGit.offline;
      }),
      hint: t(($) => {
        return $.projectGit.offlineHint;
      }),
    },
    notRepository: {
      icon: FolderGit2,
      title: t(($) => {
        return $.projectGit.notRepository;
      }),
      hint: t(($) => {
        return $.projectGit.repositoryHint;
      }),
    },
    unsupported: {
      icon: RefreshCw,
      title: t(($) => {
        return $.projectGit.unsupported;
      }),
      hint: null,
    },
    tooLarge: {
      icon: Files,
      title: t(($) => {
        return $.projectGit.tooLarge;
      }),
      hint: t(($) => {
        return $.projectGit.largeHint;
      }),
    },
    failed: {
      icon: TriangleAlert,
      title: t(($) => {
        return $.projectGit.failed;
      }),
      hint: t(($) => {
        return $.projectGit.failedHint;
      }),
    },
  };
  const { icon: Icon, title, hint } = errors[reason];
  return (
    <div
      role="status"
      className="m-auto flex flex-col items-center px-6 pb-12 text-center text-sm"
    >
      <Icon aria-hidden className="mb-4 size-6 text-muted-foreground" />
      <p className="font-medium">{title}</p>
      {hint && (
        <p className="mt-1 text-[13px] leading-5 text-muted-foreground">
          {hint}
        </p>
      )}
    </div>
  );
}

export function ProjectGitPanel({
  projectId,
  header,
}: {
  projectId: string;
  header: (title: string) => ReactNode;
}) {
  const { t } = useTranslation();
  const project = useGet(projects$).find((p) => {
    return p.id === projectId;
  });
  const reader = useGet(gitPanelReader$);
  if (!project?.path || !project.connectionId) {
    return (
      <>
        {header(
          t(($) => {
            return $.projects.unavailable;
          }),
        )}
        <div
          role="status"
          className="m-auto flex flex-col items-center gap-4 px-6 pb-12 text-center text-sm text-muted-foreground"
        >
          <FolderX aria-hidden className="size-6" />
          {t(($) => {
            return $.projectGit.folderHint;
          })}
        </div>
      </>
    );
  }

  return (
    <>
      {header(project.name)}
      {reader ? (
        <Review key={folderKey(project)} reader={reader} project={project} />
      ) : (
        <LoadingChanges />
      )}
    </>
  );
}

function FileDetail({ choice }: { choice: FileChoice }) {
  const { t } = useTranslation();
  const select = useSet(selectGitFile$);
  return (
    <div className="flex min-h-0 flex-1 flex-col border-t border-border">
      <div className="flex items-center gap-1 px-3 py-2">
        <span
          className="min-w-0 flex-1 truncate font-mono text-xs"
          title={choice.file}
        >
          {choice.file}
        </span>
        <SegmentControl
          size="xs"
          aria-label={choice.file}
          value={choice.raw ? "file" : "diff"}
          onValueChange={(value: string) => {
            select({ ...choice, raw: value === "file" });
          }}
        >
          <SegmentControlItem value="diff">
            {t(($) => {
              return $.projectGit.diff;
            })}
          </SegmentControlItem>
          <SegmentControlItem value="file">
            {t(($) => {
              return $.projectGit.file;
            })}
          </SegmentControlItem>
        </SegmentControl>
        <Button
          variant="quiet"
          size="icon-sm"
          showTooltip
          aria-label={t(($) => {
            return $.projectGit.closePreview;
          })}
          onClick={(event) => {
            // The close button unmounts. Return to the row or its collapsed group.
            event.currentTarget
              .closest("aside")
              ?.querySelector<HTMLElement>(`[data-git-group="${choice.kind}"]`)
              ?.querySelector<HTMLElement>(
                'button[aria-expanded="false"], button[aria-pressed="true"]',
              )
              ?.focus();
            select(null);
          }}
        >
          <X />
        </Button>
      </div>
      <FilePreview key={JSON.stringify(choice)} raw={choice.raw} />
    </div>
  );
}

function FilePreview({ raw }: { raw: boolean }) {
  const { t } = useTranslation();
  const result = useLastLoadable(gitDetail$);
  return (
    <div
      aria-busy={result.state === "loading"}
      className="min-h-0 flex-1 overflow-auto text-xs"
    >
      {result.state === "loading" ? (
        <LoadingChanges />
      ) : result.state === "hasError" || !result.data ? (
        <div className="px-4">
          <LoadErrorRow
            message={t(($) => {
              return $.projectGit.noPreview;
            })}
          />
        </div>
      ) : result.data.patch ? (
        <PatchPreview signals={result.data.patch} />
      ) : result.data.diff ? (
        <pre className="m-0! p-3 whitespace-pre-wrap! wrap-anywhere!">
          {result.data.diff}
        </pre>
      ) : result.data.tree ? (
        <MarkdownEventBody
          tree={result.data.tree}
          mediaPreview={false}
          className={cn(
            "[&_pre]:rounded-none! [&_pre]:border-0! [&_pre]:bg-transparent! [&_pre]:text-xs!",
            "[&_code]:whitespace-pre-wrap! [&_code]:wrap-anywhere!",
          )}
        />
      ) : (
        <p role="status" className="p-3 text-muted-foreground">
          {raw
            ? t(($) => {
                return $.projectGit.emptyFile;
              })
            : t(($) => {
                return $.projectGit.empty;
              })}
        </p>
      )}
    </div>
  );
}
