import type { Project } from "@okouai/api-contracts/validators/projects";
import { Button, cn } from "@okouai/ui";
import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { GitBranch, GitCommitHorizontal, ChevronRight } from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Link } from "../router/link.tsx";
import { ResizeSeam } from "../okou-page/resize-seam.tsx";
import { projects$ } from "../../signals/projects/projects.ts";
import {
  folderKey,
  gitReaders$,
  type Reader,
  type GitStatus,
  type GitSummary,
} from "../../signals/projects/project-git.ts";
import {
  hasChange,
  type GitTarget,
  type FileChoice,
  type GitHunks,
  type ChangeKind,
} from "../../signals/projects/project-git-review.ts";
import {
  gitSplit$,
  resizeGitSplit$,
  keyGitSplit$,
  MIN_SPLIT,
  MAX_SPLIT,
} from "../../signals/projects/project-git-split.ts";
import { folderBasename } from "./composer-project.tsx";

function Summary({ reader, base }: { reader: Reader; base: string }) {
  const result = useLastLoadable(reader.summary$);
  const status = result.state === "hasData" ? result.data : null;
  if (!status || typeof status === "string") {
    return <span className="truncate opacity-70">{base}</span>;
  }
  return <Branch status={status} />;
}
function Branch({ status }: { status: GitSummary }) {
  const { count } = status;
  const { t } = useTranslation();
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
      <span className="shrink-0">
        {count
          ? t(
              ($) => {
                return $.projectGit.count;
              },
              { n: count },
            )
          : t(($) => {
              return $.projectGit.clean;
            })}
      </span>
    </>
  );
}
export function ProjectGitSummary({
  project,
  list,
}: {
  project: Project;
  list: boolean;
}) {
  const reader = useGet(gitReaders$).get(folderKey(project));
  const { t } = useTranslation();
  const base = folderBasename(project.path ?? "");
  return (
    <Link
      pathname="/projects/:projectId"
      options={{
        pathParams: { projectId: project.id },
        searchParams: new URLSearchParams({ sidebar: "git" }),
      }}
      aria-label={t(
        ($) => {
          return $.projectGit.review;
        },
        { name: project.name },
      )}
      title={project.path ?? undefined}
      className={cn(
        "flex w-full min-w-0 items-center gap-2 rounded-lg px-2 text-nav-copy-muted hover:bg-state-hover hover:text-nav-copy focus-visible:ring-2 focus-visible:ring-ring [&>svg]:shrink-0",
        list ? "h-14 text-base" : "h-8 text-sm",
      )}
    >
      {reader ? (
        <Summary reader={reader} base={base} />
      ) : (
        <span className="truncate opacity-70">{base}</span>
      )}
      <ChevronRight className="ml-auto" size={14} />
    </Link>
  );
}

function Patch({ text, hunks }: { text: string; hunks: GitHunks }) {
  const { t } = useTranslation();
  if (!hunks.length) {
    return (
      <pre className="whitespace-pre-wrap p-3">
        {text ||
          t(($) => {
            return $.projectGit.empty;
          })}
      </pre>
    );
  }
  return (
    <div className="min-w-max font-mono text-xs leading-5">
      {hunks.map((h) => {
        let left = h.oldStart,
          right = h.newStart;
        return (
          <div key={h.oldStart + "-" + h.newStart}>
            <div className="bg-muted px-3 text-muted-foreground">
              {"@@ -" +
                h.oldStart +
                "," +
                h.oldLines +
                " +" +
                h.newStart +
                "," +
                h.newLines +
                " @@"}
            </div>
            {h.lines.map((line) => {
              const added = line.startsWith("+"),
                removed = line.startsWith("-"),
                meta = line.startsWith("\\");
              const key = left + "-" + right + line.slice(0, 1);
              const old = added || meta ? "" : left++;
              const next = removed || meta ? "" : right++;
              return (
                <div
                  key={key}
                  className={cn(
                    "whitespace-pre pr-3",
                    added && "bg-emerald-500/10",
                    removed && "bg-red-500/10",
                  )}
                >
                  <span className="inline-block w-10 select-none text-right text-muted-foreground">
                    {old}
                  </span>
                  <span className="mr-3 inline-block w-10 select-none text-right text-muted-foreground">
                    {next}
                  </span>
                  {line}
                </div>
              );
            })}
          </div>
        );
      })}
    </div>
  );
}
function FileList({
  status,
  reader,
  review,
}: {
  status: GitStatus;
  reader: Reader;
  review: GitTarget["review"];
}) {
  const { t } = useTranslation();
  const selection = useGet(review.selection$);
  const choice =
    selection?.status$ === reader.status$ && hasChange(status, selection.choice)
      ? selection.choice
      : undefined;
  const select = useSet(review.select$);
  const split = useGet(gitSplit$);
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
          const index = kind === "staged" ? 0 : 1;
          const files = status[kind];
          if (!files.length) {
            return null;
          }
          return (
            <section key={kind}>
              <h3 className="px-2 py-1 text-xs text-muted-foreground">
                {label} · {files.length}
              </h3>
              {files.map((f) => {
                const selected =
                  choice?.file === f.path && choice.kind === kind;
                const base = folderBasename(f.path);
                return (
                  <Button
                    key={f.path}
                    title={f.path}
                    variant="quiet"
                    size="sm"
                    aria-pressed={selected}
                    className="flex w-full justify-start gap-2 px-2 text-left font-mono text-xs aria-pressed:bg-state-selected"
                    onClick={() => {
                      select(reader, { file: f.path, kind, raw: false });
                    }}
                  >
                    <span className="truncate">{base}</span>
                    <span className="min-w-0 flex-1 truncate text-muted-foreground">
                      {f.path.slice(0, -base.length)}
                    </span>
                    <span className="shrink-0 text-muted-foreground">
                      {f.xy[index]}
                    </span>
                  </Button>
                );
              })}
            </section>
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
                resize(event.currentTarget, event.pointerId, review.owner);
              }
            }}
            onKeyDown={(event) => {
              if (keyResize(event.key)) {
                event.preventDefault();
              }
            }}
            className="z-10"
          />
          <FileDetail reader={reader} review={review} choice={choice} />
        </>
      )}
    </div>
  );
}
function Review({
  project,
  reader,
  review,
}: {
  project: Project;
  reader: Reader;
  review: GitTarget["review"];
}) {
  const { t } = useTranslation();
  const result = useLastLoadable(reader.status$);
  const status =
    result.state === "hasData"
      ? result.data
      : result.state === "hasError"
        ? "failed"
        : null;
  const ready = typeof status === "object" ? status : null;
  const errors = {
    offline: t(($) => {
      return $.projectGit.offline;
    }),
    failed: t(($) => {
      return $.projectGit.failed;
    }),
    notRepository: t(($) => {
      return $.projectGit.notRepository;
    }),
    tooLarge: t(($) => {
      return $.projectGit.tooLarge;
    }),
    unsupported: t(($) => {
      return $.projectGit.unsupported;
    }),
  };
  return (
    <>
      <div className="flex items-center gap-2 px-4 py-3">
        <div className="min-w-0 flex-1">
          {ready && (
            <div className="flex items-center gap-2 text-sm">
              <Branch status={ready} />
            </div>
          )}
          <div
            title={project.path ?? undefined}
            className="truncate text-xs text-muted-foreground"
          >
            {project.path}
          </div>
        </div>
      </div>
      {ready && <FileList reader={reader} status={ready} review={review} />}
      {typeof status === "string" && (
        <p className="p-4 text-sm text-muted-foreground">{errors[status]}</p>
      )}
    </>
  );
}
export function ProjectGitPanel({
  target,
  header,
}: {
  target: GitTarget;
  header: (title: string) => ReactNode;
}) {
  const { t } = useTranslation();
  const project = useGet(projects$).find((p) => {
    return p.id === target.projectId;
  });
  const readers = useGet(gitReaders$);
  if (!project?.path || !project.connectionId) {
    return header(
      t(($) => {
        return $.projects.unavailable;
      }),
    );
  }
  const reader = readers.get(folderKey(project));
  return (
    <>
      {header(
        t(
          ($) => {
            return $.projectGit.title;
          },
          { name: project.name },
        ),
      )}
      {reader && (
        <Review
          key={folderKey(project)}
          reader={reader}
          project={project}
          review={target.review}
        />
      )}
    </>
  );
}
function FileDetail({
  reader,
  review,
  choice,
}: {
  reader: Reader;
  review: GitTarget["review"];
  choice: FileChoice;
}) {
  const { t } = useTranslation();
  const result = useLoadable(review.detail$);
  const select = useSet(review.select$);
  return (
    <div className="flex min-h-0 flex-1 flex-col border-t border-border">
      <div className="flex items-center gap-1 px-3 py-2">
        <span
          className="min-w-0 flex-1 truncate font-mono text-xs"
          title={choice.file}
        >
          {choice.file}
        </span>
        {[false, true].map((raw) => {
          return (
            <Button
              key={String(raw)}
              size="sm"
              variant="quiet"
              aria-pressed={raw === choice.raw}
              className="px-2 text-xs aria-pressed:bg-state-selected"
              onClick={() => {
                select(reader, { ...choice, raw });
              }}
            >
              {raw
                ? t(($) => {
                    return $.projectGit.file;
                  })
                : t(($) => {
                    return $.projectGit.diff;
                  })}
            </Button>
          );
        })}
      </div>
      <div
        aria-busy={result.state === "loading"}
        className="min-h-0 flex-1 overflow-auto text-xs"
        key={JSON.stringify(choice)}
      >
        {result.state === "loading" ? null : result.state === "hasError" ||
          !result.data ? (
          <p className="p-4">
            {t(($) => {
              return $.projectGit.noPreview;
            })}
          </p>
        ) : choice.raw ? (
          <pre className="p-3">{result.data.text}</pre>
        ) : (
          <Patch text={result.data.text} hunks={result.data.hunks} />
        )}
      </div>
    </div>
  );
}
