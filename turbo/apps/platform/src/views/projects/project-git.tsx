import {
  gitDialogId$,
  showGitDialog$,
} from "../../signals/projects/project-git-dialog.ts";
import type { Project } from "@okouai/api-contracts/validators/projects";
import { Button, Dialog, DialogContent, DialogTitle, cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  GitBranch,
  RefreshCw,
  GitCommitHorizontal,
  ChevronRight,
} from "lucide-react";
import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { openProjectGit$ } from "../../signals/chat-page/thread-sidebar-coordinator.ts";
import { projects$ } from "../../signals/projects/projects.ts";
import {
  folderKey,
  gitReaders$,
  type Reader,
  type GitHunks,
  type GitStatus,
  type ChangeKind,
} from "../../signals/projects/project-git.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { folderBasename } from "./composer-project.tsx";

function Summary({ reader, base }: { reader: Reader; base: string }) {
  const status = useGet(reader.snapshot$);
  const { t } = useTranslation();
  if (!status || typeof status === "string") {
    return <span className="truncate opacity-70">{base}</span>;
  }
  return (
    <>
      {status.branch ? (
        <GitBranch size={12} />
      ) : (
        <GitCommitHorizontal size={12} />
      )}
      <span className="truncate">{status.branch ?? status.oid}</span>
      <span className="shrink-0">
        {status.files.length
          ? t(
              ($) => {
                return $.projectGit.count;
              },
              { n: status.files.length },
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
  touch,
  list,
}: {
  project: Project;
  touch: boolean;
  list: boolean;
}) {
  const reader = useGet(gitReaders$).get(folderKey(project));
  const open = useSet(openProjectGit$);
  const { t } = useTranslation();
  const base = folderBasename(project.path ?? "");
  return (
    <button
      type="button"
      aria-label={t(
        ($) => {
          return $.projectGit.review;
        },
        { name: project.name },
      )}
      title={project.path ?? undefined}
      className={cn(
        "z-10 col-start-1 row-start-1 flex min-w-0 items-center gap-1 self-end rounded text-left text-xs leading-4 text-nav-copy-muted hover:bg-state-hover hover:text-nav-copy focus-visible:ring-2 focus-visible:ring-ring [&>svg]:shrink-0",
        list ? "mb-1 ml-12 h-6" : "ml-8 h-4",
        touch
          ? "mr-24"
          : "mr-8 group-hover/project:mr-18 group-focus-within/project:mr-18",
      )}
      onClick={() => {
        return open(project.id);
      }}
    >
      {reader ? (
        <Summary reader={reader} base={base} />
      ) : (
        <span className="truncate opacity-70">{base}</span>
      )}
      <ChevronRight size={12} />
    </button>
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
function FileList({ status, reader }: { status: GitStatus; reader: Reader }) {
  const { t } = useTranslation();
  const detail = useGet(reader.detail$);
  const select = useSet(reader.select$);
  const signal = useGet(pageSignal$);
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
    <>
      <div
        className={cn(
          "min-h-0 overflow-y-auto px-2 pb-2",
          detail && "max-h-[38%]",
        )}
      >
        {groups.map(([kind, label]) => {
          const index = kind === "staged" ? 0 : 1;
          const files = status.files.filter((f) => {
            return kind === "untracked"
              ? f.xy === "??"
              : f.xy !== "??" && f.xy[index] !== ".";
          });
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
                  detail?.choice.file === f.path && detail.choice.kind === kind;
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
                      return detach(
                        select({ file: f.path, kind, raw: false }, signal),
                        Reason.DomCallback,
                      );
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
      <FileDetail reader={reader} />
    </>
  );
}
function Review({ project, reader }: { project: Project; reader: Reader }) {
  const { t } = useTranslation();
  const status = useGet(reader.snapshot$);
  const refresh = useSet(reader.refresh$);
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
              {ready.branch ? (
                <GitBranch size={15} />
              ) : (
                <GitCommitHorizontal size={15} />
              )}
              <span className="truncate" title={ready.branch ?? undefined}>
                {ready.branch ?? ready.oid}
              </span>
              <span className="shrink-0 text-xs text-muted-foreground">
                {ready.files.length
                  ? t(
                      ($) => {
                        return $.projectGit.count;
                      },
                      { n: ready.files.length },
                    )
                  : t(($) => {
                      return $.projectGit.clean;
                    })}
              </span>
            </div>
          )}
          <div
            title={project.path ?? undefined}
            className="truncate text-xs text-muted-foreground"
          >
            {project.path}
          </div>
        </div>
        <Button
          variant="quiet"
          size="icon-sm"
          aria-label={t(($) => {
            return $.projectGit.refresh;
          })}
          onClick={() => {
            return refresh();
          }}
        >
          <RefreshCw size={16} />
        </Button>
      </div>
      {ready ? (
        <FileList reader={reader} status={ready} />
      ) : (
        <p className="p-4 text-sm text-muted-foreground">
          {typeof status === "string"
            ? errors[status]
            : t(($) => {
                return $.projectGit.loading;
              })}
        </p>
      )}
    </>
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
      {reader ? (
        <Review reader={reader} project={project} />
      ) : (
        <p className="p-4 text-sm">
          {t(($) => {
            return $.projectGit.loading;
          })}
        </p>
      )}
    </>
  );
}
export function ProjectGitDialog() {
  const id = useGet(gitDialogId$);
  const show = useSet(showGitDialog$);
  return id ? (
    <Dialog
      open
      onOpenChange={(value) => {
        if (!value) {
          show(null);
        }
      }}
    >
      <DialogContent contentClassName="flex h-[80dvh] min-h-0 flex-col gap-0">
        <ProjectGitPanel
          projectId={id}
          header={(title) => {
            return <DialogTitle>{title}</DialogTitle>;
          }}
        />
      </DialogContent>
    </Dialog>
  ) : null;
}

function FileDetail({ reader }: { reader: Reader }) {
  const { t } = useTranslation();
  const detail = useGet(reader.detail$);
  const select = useSet(reader.select$);
  const signal = useGet(pageSignal$);
  return (
    <>
      {" "}
      {detail && (
        <div className="flex min-h-0 flex-1 flex-col border-t border-border">
          <div className="flex items-center gap-1 px-3 py-2">
            <span
              className="min-w-0 flex-1 truncate font-mono text-xs"
              title={detail.choice.file}
            >
              {detail.choice.file}
            </span>
            {[false, true].map((raw) => {
              return (
                <Button
                  key={String(raw)}
                  size="sm"
                  variant="quiet"
                  aria-pressed={raw === detail.choice.raw}
                  className="px-2 text-xs aria-pressed:bg-state-selected"
                  onClick={() => {
                    return detach(
                      select({ ...detail.choice, raw }, signal),
                      Reason.DomCallback,
                    );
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
            className="min-h-0 flex-1 overflow-auto text-xs"
            key={JSON.stringify(detail.choice)}
          >
            {detail.failed ? (
              <p className="p-4">
                {t(($) => {
                  return $.projectGit.noPreview;
                })}
              </p>
            ) : detail.text === undefined ? (
              <p className="p-4">
                {t(($) => {
                  return $.projectGit.loading;
                })}
              </p>
            ) : detail.choice.raw ? (
              <pre className="p-3">{detail.text}</pre>
            ) : (
              <Patch text={detail.text} hunks={detail.hunks ?? []} />
            )}
          </div>
        </div>
      )}
    </>
  );
}
