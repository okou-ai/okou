import { SIDEBAR_LINE_CLASS } from "../okou-page/sidebar-surface.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { Collapsible } from "@base-ui/react/collapsible";
import { ChatPanelEmptyState } from "../okou-page/chat-panel-empty-state.tsx";
import {
  PanelBody,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuRadioGroup,
  DropdownMenuRadioItem,
  DropdownMenuRadioItemIndicator,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  TabsTrigger,
  PanelClose,
  Button,
  cn,
  LoadErrorRow,
  SegmentControl,
  SegmentControlItem,
  Skeleton,
} from "@okouai/ui";
import {
  useGet,
  useSet,
  useLastLoadable,
  useLoadableState,
} from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { detach, Reason } from "../../signals/utils.ts";
import {
  ChevronDown,
  Folder,
  FolderOpen,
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
} from "lucide-react";

import { MarkdownEventBody } from "../components/markdown.tsx";
import { useTranslation } from "react-i18next";
import { openProjectGit$ } from "../../signals/chat-page/panel-coordinator.ts";
import { ResizeSeam } from "../okou-page/resize-seam.tsx";
import { terminalTheme$ } from "../../signals/terminal-themes.ts";
import { nodePanel } from "../../signals/remote-node.ts";
import {
  folderKey,
  gitSummaries$,
  gitPanelStatus$,
  retryGitPanel$,
  gitDetail$,
  type GitStatus,
  type GitStatusError,
  type GitSummary,
} from "../../signals/projects/project-git.ts";
import {
  hasChange,
  gitSelection$,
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
  const open = useSet(openProjectGit$);
  const { t } = useTranslation();
  const base = folderBasename(project.path ?? "");
  const description = `project-git-${list ? "list" : "sidebar"}-${project.id}`;
  return (
    <button
      type="button"
      onClick={() => {
        open(project.id);
      }}
      aria-label={t(
        ($) => {
          return $.projectGit.review;
        },
        { name: project.name },
      )}
      aria-describedby={description}
      className={cn(
        SIDEBAR_LINE_CLASS,
        "flex w-full gap-2 rounded-lg px-2 text-left text-nav-copy-muted hover:bg-state-hover hover:text-nav-copy focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring [&>svg]:shrink-0",
        list ? "h-14 text-base" : "text-sm",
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
        <ChevronRight className="shrink-0" size={14} />
      </span>
    </button>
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
    <PanelBody scrollable={false} className="flex flex-col">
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
    </PanelBody>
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
    <PanelBody role="status" focusable="native" contentClassName="flex">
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
    </PanelBody>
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

function ReviewHeader({
  project,
  status,
  ready,
  loading,
}: {
  readonly project: Project;
  readonly status: GitStatus | GitStatusError | null;
  readonly ready: GitStatus | null;
  readonly loading: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div
      className="flex shrink-0 items-center gap-2 px-3 py-1.5 text-[13px]"
      aria-busy={loading}
    >
      {ready && (
        <>
          <div className="flex min-w-0 max-w-1/2 items-center gap-2 font-medium [&>svg]:shrink-0 mac-window:select-text">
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
        className="min-w-0 flex-1 truncate text-xs text-muted-foreground mac-window:select-text"
      >
        {project.path}
      </span>
      {loading && status && (
        <LoaderCircle
          aria-hidden
          className="size-4 shrink-0 motion-safe:animate-spin"
        />
      )}
      {ready && ready.count > 0 && (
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

function Review({ project }: { project: Project }) {
  const result = useLastLoadable(gitPanelStatus$);
  const status =
    result.state === "hasData"
      ? result.data
      : result.state === "hasError"
        ? "offline"
        : null;
  const loading =
    useLoadableState(gitPanelStatus$) === "loading" || status === null;
  const ready = typeof status === "object" ? status : null;

  return (
    <>
      <ReviewHeader
        project={project}
        status={status}
        ready={ready}
        loading={loading}
      />
      <ReviewChangesBody status={status} ready={ready} />
    </>
  );
}

function ReadFailure({ reason }: { reason: GitStatusError }) {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const [retrying, retry] = useLoadableSet(retryGitPanel$);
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
      {(reason === "offline" || reason === "failed") && (
        <Button
          type="button"
          variant="outline"
          size="sm"
          className="mt-3"
          pending={retrying.state === "loading"}
          onClick={() => {
            detach(retry(signal), Reason.DomCallback);
          }}
        >
          {t(($) => {
            return $.chat.workspace.retry;
          })}
        </Button>
      )}
    </div>
  );
}

function ProjectName({ project }: { readonly project: Project }) {
  return (
    <>
      <Folder aria-hidden />
      <span className="flex min-w-0 flex-1 flex-col text-start leading-4">
        <span className="truncate" dir="auto">
          {project.name}
        </span>
        <span
          className="truncate font-mono text-xs text-muted-foreground"
          dir="ltr"
        >
          {project.path}
        </span>
      </span>
    </>
  );
}

export function ProjectTab({
  menuOnly = false,
}: {
  readonly menuOnly?: boolean;
}) {
  const { t } = useTranslation();
  const projects = useGet(nodePanel.localProjects$);
  const project = useGet(nodePanel.project$);
  const select = useSet(nodePanel.selectProject$);
  const label = t(($) => {
    return $.projects.projects;
  });
  const items = (
    <>
      <DropdownMenuRadioGroup
        aria-label={label}
        value={project?.id ?? null}
        onValueChange={select}
      >
        {projects.map((item) => {
          return (
            <DropdownMenuRadioItem key={item.id} value={item.id} closeOnClick>
              <ProjectName project={item} />
              <DropdownMenuRadioItemIndicator />
            </DropdownMenuRadioItem>
          );
        })}
      </DropdownMenuRadioGroup>
      {project && (
        <>
          <DropdownMenuSeparator />
          <DropdownMenuItem
            onClick={() => {
              select(null);
            }}
          >
            <FolderOpen />
            {label}
          </DropdownMenuItem>
        </>
      )}
    </>
  );
  if (menuOnly) {
    return items;
  }
  return (
    <DropdownMenu>
      <DropdownMenuTrigger
        disabled={!projects.length}
        render={
          <TabsTrigger value="project" className="min-w-0 max-w-64 shrink">
            <FolderOpen aria-hidden />
            <span className="truncate" dir="auto">
              {project && <span className="sr-only">{label} · </span>}
              {project?.name ?? label}
            </span>
            {projects.length > 0 && <ChevronDown aria-hidden />}
          </TabsTrigger>
        }
      />
      <DropdownMenuContent align="start" localPortal className="w-72">
        {items}
      </DropdownMenuContent>
    </DropdownMenu>
  );
}

export function ProjectWorkspace() {
  const { t } = useTranslation();
  const id = useGet(nodePanel.projectId$);
  const project = useGet(nodePanel.project$);
  const projects = useGet(nodePanel.localProjects$);
  const select = useSet(nodePanel.selectProject$);
  if (project) {
    return <Review key={folderKey(project)} project={project} />;
  }
  if (id || !projects.length) {
    return (
      <div
        role="status"
        className="m-auto flex flex-col items-center gap-3 px-6 pb-12 text-center text-sm text-muted-foreground"
      >
        <FolderX aria-hidden className="size-6" />
        {id
          ? t(($) => {
              return $.projectGit.folderHint;
            })
          : t(($) => {
              return $.projects.noMatches;
            })}
        {projects.length > 0 && (
          <Button
            variant="outline"
            size="sm"
            onClick={() => {
              select(null);
            }}
          >
            {t(($) => {
              return $.projects.projects;
            })}
          </Button>
        )}
      </div>
    );
  }
  return (
    <PanelBody contentClassName="p-2">
      {projects.map((item) => {
        return (
          <Button
            key={item.id}
            variant="quiet"
            className="h-auto w-full justify-start gap-3 py-2.5 font-normal text-foreground"
            onClick={() => {
              select(item.id);
            }}
          >
            <ProjectName project={item} />
            <ChevronRight aria-hidden className="text-muted-foreground" />
          </Button>
        );
      })}
    </PanelBody>
  );
}

function FileDetail({ choice }: { choice: FileChoice }) {
  const { t } = useTranslation();
  const select = useSet(selectGitFile$);
  return (
    <div className="flex min-h-0 flex-1 flex-col border-t border-border">
      <div className="flex items-center gap-1 px-3 py-1">
        <span
          className="min-w-0 flex-1 truncate font-mono text-xs mac-window:select-text"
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
        <PanelClose
          aria-label={t(($) => {
            return $.projectGit.closePreview;
          })}
          onClick={(event) => {
            // The close button unmounts. Return to the row or its collapsed group.
            event.currentTarget
              .closest('[role="tabpanel"]')
              ?.querySelector<HTMLElement>(`[data-git-group="${choice.kind}"]`)
              ?.querySelector<HTMLElement>(
                'button[aria-expanded="false"], button[aria-pressed="true"]',
              )
              ?.focus();
            select(null);
          }}
        />
      </div>
      <FilePreview key={JSON.stringify(choice)} raw={choice.raw} />
    </div>
  );
}

function FilePreview({ raw }: { raw: boolean }) {
  const { t } = useTranslation();
  const result = useLastLoadable(gitDetail$);
  const palette = useGet(terminalTheme$);
  const colors = {
    backgroundColor: palette.background,
    color: palette.foreground,
    "--diffs-background": palette.background,
    "--diffs-foreground": palette.foreground,
    "--diffs-token-comment": palette.brightBlack,
    "--diffs-token-string-expression": palette.green,
    "--diffs-token-string": palette.green,
    "--diffs-token-keyword": palette.magenta,
    "--diffs-token-constant": palette.yellow,
    "--diffs-token-parameter": palette.cyan,
    "--diffs-token-function": palette.blue,
    "--diffs-token-punctuation": palette.foreground,
    "--diffs-token-link": palette.cyan,
    "--diffs-token-inserted": palette.green,
    "--diffs-token-deleted": palette.red,
    "--diffs-addition-color-override": palette.green,
    "--diffs-deletion-color-override": palette.red,
    "--diffs-modified-color-override": palette.blue,
  };
  return (
    <div
      aria-busy={result.state === "loading"}
      style={raw ? undefined : colors}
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
