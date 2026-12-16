import type {
  PeopleCellValue,
  PeopleEmailStatus,
  PeopleListColumn,
  PeopleListDetail,
  PeopleListRow,
  UpdatePeopleListRowInput,
} from "@okouai/api-contracts/contracts/people";
import {
  Badge,
  Button,
  Checkbox,
  FullscreenPanel,
  Input,
  Skeleton,
  cn,
} from "@okouai/ui";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import {
  ArrowUpDown,
  ChevronDown,
  ChevronRight,
  Download,
  ExternalLink,
  Mail,
  Maximize,
  Minimize,
  RefreshCw,
  Search,
  Sparkles,
  ThumbsDown,
  ThumbsUp,
  X,
} from "lucide-react";
import { useTranslation } from "react-i18next";

import type {
  PeopleListFilterTab,
  PeopleListSignals,
  PeopleListSortState,
} from "../../signals/chat-page/people-list-block.ts";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";

function formatCellPlainText(value: PeopleCellValue | undefined): string {
  if (value === undefined || value === null) {
    return "";
  }
  if (typeof value === "string") {
    return value;
  }
  if (typeof value === "number" || typeof value === "boolean") {
    return String(value);
  }
  if (Array.isArray(value)) {
    return value.join(", ");
  }
  return value.url ? `${value.label} (${value.url})` : value.label;
}

function escapeCsvField(value: string): string {
  if (/[",\n\r]/.test(value)) {
    return `"${value.replace(/"/g, '""')}"`;
  }
  return value;
}

function downloadPeopleCsv(
  list: PeopleListDetail,
  rows: readonly PeopleListRow[],
): void {
  const visibleColumns = list.columns.filter((col) => {
    return col.visible !== false;
  });
  const headers = [
    "Name",
    "Role",
    "Organization",
    "Location",
    "Email",
    "Email Status",
    "Profile URL",
    "Feedback",
    "Selected",
    ...visibleColumns.map((col) => {
      return col.label;
    }),
    "Why Match",
    "Why Now",
    "User Notes",
  ];
  const lines = [headers.map(escapeCsvField).join(",")];
  for (const row of rows) {
    const cells = [
      row.name,
      row.role ?? "",
      row.organization ?? "",
      row.location ?? "",
      row.email ?? "",
      row.emailStatus,
      row.profileUrl ?? "",
      row.feedback,
      row.isSelected ? "true" : "false",
      ...visibleColumns.map((col) => {
        return formatCellPlainText(row.fields[col.key]);
      }),
      row.whyMatch ?? "",
      row.whyNow ?? "",
      row.userNotes ?? "",
    ];
    lines.push(cells.map(escapeCsvField).join(","));
  }
  const blob = new Blob([lines.join("\n")], {
    type: "text/csv;charset=utf-8",
  });
  const url = URL.createObjectURL(blob);
  const anchor = document.createElement("a");
  anchor.href = url;
  anchor.download = `${list.title.toLowerCase().replace(/[^a-z0-9]+/g, "-") || "people-list"}.csv`;
  anchor.click();
  URL.revokeObjectURL(url);
}

function filterAndSortRows(
  rows: readonly PeopleListRow[],
  tab: PeopleListFilterTab,
  search: string,
  sort: PeopleListSortState | null,
): readonly PeopleListRow[] {
  const q = search.trim().toLowerCase();
  const base = rows.filter((row) => {
    if (tab === "liked" && row.feedback !== "liked") {
      return false;
    }
    if (tab === "disliked" && row.feedback !== "disliked") {
      return false;
    }
    if (tab === "selected" && !row.isSelected) {
      return false;
    }
    if (!q) {
      return true;
    }
    const haystack = [
      row.name,
      row.role ?? "",
      row.organization ?? "",
      row.location ?? "",
      row.email ?? "",
      row.whyMatch ?? "",
      row.whyNow ?? "",
      ...Object.values(row.fields).map(formatCellPlainText),
    ]
      .join(" ")
      .toLowerCase();
    return haystack.includes(q);
  });

  if (!sort) {
    return base;
  }
  const dir = sort.direction === "asc" ? 1 : -1;
  return [...base].sort((a, b) => {
    const av = a.fields[sort.key];
    const bv = b.fields[sort.key];
    if (typeof av === "number" && typeof bv === "number") {
      return (av - bv) * dir;
    }
    return formatCellPlainText(av).localeCompare(formatCellPlainText(bv)) * dir;
  });
}

function EmailStatusBadge({ status }: { readonly status: PeopleEmailStatus }) {
  const { t } = useTranslation();
  if (status === "none") {
    return null;
  }
  const toneClass =
    status === "valid"
      ? "border-emerald-500/30 bg-emerald-500/10 text-emerald-700 dark:text-emerald-400"
      : status === "accept_all"
        ? "border-amber-500/30 bg-amber-500/10 text-amber-700 dark:text-amber-400"
        : status === "invalid"
          ? "border-destructive/30 bg-destructive/10 text-destructive"
          : "border-border/70 bg-muted/50 text-muted-foreground";

  const label =
    status === "valid"
      ? t(($) => {
          return $.people.list.emailStatus.valid;
        })
      : status === "accept_all"
        ? t(($) => {
            return $.people.list.emailStatus.accept_all;
          })
        : status === "invalid"
          ? t(($) => {
              return $.people.list.emailStatus.invalid;
            })
          : t(($) => {
              return $.people.list.emailStatus.unverified;
            });

  return (
    <span
      className={cn(
        "inline-flex items-center rounded-md border px-1.5 py-0.5 text-[10px] font-medium",
        toneClass,
      )}
    >
      {label}
    </span>
  );
}

function LinkCell({ value }: { readonly value: PeopleCellValue }) {
  if (value !== null && typeof value === "object" && !Array.isArray(value)) {
    return value.url ? (
      <a
        href={value.url}
        target="_blank"
        rel="noreferrer"
        className="inline-flex items-center gap-1 text-primary hover:underline"
      >
        <span className="truncate max-w-[160px]">{value.label}</span>
        <ExternalLink size={11} className="shrink-0" />
      </a>
    ) : (
      <span>{value.label}</span>
    );
  }
  const text = formatCellPlainText(value);
  if (/^https?:\/\//i.test(text)) {
    return (
      <a
        href={text}
        target="_blank"
        rel="noreferrer"
        className="inline-flex items-center gap-1 text-primary hover:underline"
      >
        <span className="truncate max-w-[160px]">
          {text.replace(/^https?:\/\//i, "")}
        </span>
        <ExternalLink size={11} className="shrink-0" />
      </a>
    );
  }
  return <span>{text}</span>;
}

function DynamicCell({
  column,
  value,
}: {
  readonly column: PeopleListColumn;
  readonly value: PeopleCellValue | undefined;
}) {
  const { t } = useTranslation();
  if (value === undefined || value === null || value === "") {
    return <span className="text-muted-foreground">—</span>;
  }

  switch (column.type) {
    case "badge": {
      const items = Array.isArray(value)
        ? value
        : [formatCellPlainText(value)];
      return (
        <div className="flex flex-wrap gap-1">
          {items.map((item) => {
            return (
              <Badge key={item} className="text-[11px]">
                {item}
              </Badge>
            );
          })}
        </div>
      );
    }
    case "number": {
      return (
        <span className="font-medium tabular-nums text-foreground">
          {typeof value === "number"
            ? value.toLocaleString()
            : formatCellPlainText(value)}
        </span>
      );
    }
    case "link": {
      return <LinkCell value={value} />;
    }
    case "signal": {
      return (
        <span className="inline-flex items-center gap-1 rounded-md border border-primary/25 bg-primary/5 px-2 py-0.5 text-xs text-foreground">
          <Sparkles size={11} className="shrink-0 text-primary" />
          <span className="truncate max-w-[200px]">
            {formatCellPlainText(value)}
          </span>
        </span>
      );
    }
    case "boolean": {
      const truthy = value === true || value === "true";
      return (
        <Badge
          className={cn(
            "text-[11px]",
            !truthy && "bg-transparent text-muted-foreground",
          )}
        >
          {truthy
            ? t(($) => {
                return $.people.list.detail.yes;
              })
            : t(($) => {
                return $.people.list.detail.no;
              })}
        </Badge>
      );
    }
    case "date":
    case "text": {
      return (
        <span className="line-clamp-2 max-w-[220px] text-xs text-foreground">
          {formatCellPlainText(value)}
        </span>
      );
    }
  }
}

function RowDetailDrawer({
  row,
  notesValue,
  saved,
  onNotesChange,
  onSaveNotes,
}: {
  readonly row: PeopleListRow;
  readonly notesValue: string;
  readonly saved: boolean;
  readonly onNotesChange: (value: string) => void;
  readonly onSaveNotes: () => void;
}) {
  const { t } = useTranslation();

  return (
    <div className="space-y-3 bg-muted/20 px-4 py-3 text-xs">
      <div className="grid gap-3 sm:grid-cols-2">
        {row.whyMatch && (
          <div className="space-y-1">
            <div className="font-medium text-foreground">
              {t(($) => {
                return $.people.list.detail.whyMatch;
              })}
            </div>
            <p className="leading-5 text-muted-foreground">{row.whyMatch}</p>
          </div>
        )}
        {row.whyNow && (
          <div className="space-y-1">
            <div className="font-medium text-foreground">
              {t(($) => {
                return $.people.list.detail.whyNow;
              })}
            </div>
            <p className="leading-5 text-muted-foreground">{row.whyNow}</p>
          </div>
        )}
      </div>

      {row.evidence.length > 0 && (
        <div className="space-y-1.5">
          <div className="font-medium text-foreground">
            {t(($) => {
              return $.people.list.detail.evidence;
            })}
          </div>
          <ul className="space-y-1.5">
            {row.evidence.map((item) => {
              const itemKey = `${item.label}|${item.url ?? ""}|${item.observedAt ?? ""}|${item.quote ?? ""}`;
              return (
                <li
                  key={itemKey}
                  className="rounded-md border border-border/60 bg-background px-2.5 py-1.5"
                >
                  <div className="flex items-center justify-between gap-2">
                    {item.url ? (
                      <a
                        href={item.url}
                        target="_blank"
                        rel="noreferrer"
                        className="inline-flex items-center gap-1 font-medium text-primary hover:underline"
                      >
                        <span>{item.label}</span>
                        <ExternalLink size={11} />
                      </a>
                    ) : (
                      <span className="font-medium text-foreground">
                        {item.label}
                      </span>
                    )}
                    {item.observedAt && (
                      <span className="text-[11px] text-muted-foreground tabular-nums">
                        {item.observedAt}
                      </span>
                    )}
                  </div>
                  {item.quote && (
                    <p className="mt-1 text-muted-foreground">“{item.quote}”</p>
                  )}
                </li>
              );
            })}
          </ul>
        </div>
      )}

      <div className="space-y-1.5">
        <div className="flex items-center justify-between">
          <span className="font-medium text-foreground">
            {t(($) => {
              return $.people.list.detail.notes;
            })}
          </span>
          {saved && (
            <span className="text-[11px] text-emerald-700 dark:text-emerald-400">
              {t(($) => {
                return $.people.list.detail.saved;
              })}
            </span>
          )}
        </div>
        <div className="flex items-center gap-2">
          <Input
            type="text"
            value={notesValue}
            onChange={(event) => {
              onNotesChange(event.target.value);
            }}
            placeholder={t(($) => {
              return $.people.list.detail.notesPlaceholder;
            })}
            className="h-8 text-xs"
          />
          <Button
            type="button"
            variant="outline"
            size="sm"
            onClick={onSaveNotes}
          >
            {t(($) => {
              return $.people.list.detail.saveNotes;
            })}
          </Button>
        </div>
      </div>
    </div>
  );
}

function PeopleListHeader({
  list,
  fullscreen,
  onRefresh,
  onExportCsv,
  onToggleFullscreen,
  onClose,
}: {
  readonly list: PeopleListDetail | null | undefined;
  readonly fullscreen: boolean;
  readonly onRefresh: () => void;
  readonly onExportCsv: () => void;
  readonly onToggleFullscreen?: () => void;
  readonly onClose?: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex min-h-14 shrink-0 items-center gap-2 border-b border-border/60 px-4">
      <div className="min-w-0 flex-1">
        <div className="flex items-center gap-2">
          <h3 className="truncate text-sm font-semibold text-foreground">
            {list?.title ??
              t(($) => {
                return $.people.list.badge;
              })}
          </h3>
          {list?.skillSlug && (
            <Badge className="shrink-0 text-[11px]">{list.skillSlug}</Badge>
          )}
        </div>
        {list?.criteriaSummary && (
          <p className="truncate text-xs text-muted-foreground">
            {list.criteriaSummary}
          </p>
        )}
      </div>
      <Button
        type="button"
        variant="quiet"
        size="icon-sm"
        onClick={onRefresh}
        aria-label={t(($) => {
          return $.people.list.refresh;
        })}
      >
        <RefreshCw size={15} />
      </Button>
      {list && (
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          onClick={onExportCsv}
          aria-label={t(($) => {
            return $.people.list.exportCsv;
          })}
        >
          <Download size={15} />
        </Button>
      )}
      {onToggleFullscreen && (
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          onClick={onToggleFullscreen}
          className="hidden xl:inline-flex"
          aria-label={
            fullscreen
              ? t(($) => {
                  return $.artifacts.actions.exitFullscreen;
                })
              : t(($) => {
                  return $.artifacts.actions.enterFullscreen;
                })
          }
        >
          {fullscreen ? <Minimize size={15} /> : <Maximize size={15} />}
        </Button>
      )}
      {onClose && (
        <Button
          type="button"
          variant="quiet"
          size="icon-sm"
          onClick={onClose}
          aria-label={t(($) => {
            return $.people.list.badge;
          })}
        >
          <X size={16} />
        </Button>
      )}
    </div>
  );
}

function PeopleListToolbar({
  list,
  tab,
  search,
  onTabChange,
  onSearchChange,
}: {
  readonly list: PeopleListDetail;
  readonly tab: PeopleListFilterTab;
  readonly search: string;
  readonly onTabChange: (tab: PeopleListFilterTab) => void;
  readonly onSearchChange: (value: string) => void;
}) {
  const { t } = useTranslation();
  const tabs: readonly { readonly id: PeopleListFilterTab; readonly label: string }[] =
    [
      {
        id: "all",
        label: t(
          ($) => {
            return $.people.list.tabs.all;
          },
          { count: list.totalCount },
        ),
      },
      {
        id: "liked",
        label: t(
          ($) => {
            return $.people.list.tabs.liked;
          },
          { count: list.likedCount },
        ),
      },
      {
        id: "selected",
        label: t(
          ($) => {
            return $.people.list.tabs.selected;
          },
          { count: list.selectedCount },
        ),
      },
      {
        id: "disliked",
        label: t(
          ($) => {
            return $.people.list.tabs.disliked;
          },
          { count: list.dislikedCount },
        ),
      },
    ];

  return (
    <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-b border-border/60 px-4 py-2.5">
      <div className="flex flex-wrap items-center gap-1">
        {tabs.map((item) => {
          const active = tab === item.id;
          return (
            <button
              key={item.id}
              type="button"
              onClick={() => {
                onTabChange(item.id);
              }}
              className={cn(
                "rounded-md px-2.5 py-1 text-xs font-medium transition-colors tabular-nums",
                active
                  ? "bg-muted text-foreground"
                  : "text-muted-foreground hover:text-foreground",
              )}
            >
              {item.label}
            </button>
          );
        })}
      </div>

      <div className="relative w-full sm:w-56">
        <Search
          size={14}
          className="pointer-events-none absolute left-2.5 top-1/2 -translate-y-1/2 text-muted-foreground"
        />
        <Input
          type="search"
          value={search}
          onChange={(event) => {
            onSearchChange(event.target.value);
          }}
          placeholder={t(($) => {
            return $.people.list.searchPlaceholder;
          })}
          className="h-8 pl-8 text-xs"
        />
      </div>
    </div>
  );
}

function PersonIdentityCell({
  row,
  expanded,
  onToggleExpand,
}: {
  readonly row: PeopleListRow;
  readonly expanded: boolean;
  readonly onToggleExpand: () => void;
}) {
  return (
    <div className="flex items-start gap-1.5">
      <button
        type="button"
        onClick={onToggleExpand}
        className="mt-0.5 shrink-0 rounded p-0.5 text-muted-foreground hover:bg-muted hover:text-foreground"
        aria-label={row.name}
      >
        {expanded ? <ChevronDown size={13} /> : <ChevronRight size={13} />}
      </button>
      <div className="min-w-0">
        <div className="flex items-center gap-1.5">
          <button
            type="button"
            onClick={onToggleExpand}
            className="truncate font-medium text-foreground hover:underline"
          >
            {row.name}
          </button>
          {row.profileUrl && (
            <a
              href={row.profileUrl}
              target="_blank"
              rel="noreferrer"
              className="shrink-0 text-muted-foreground hover:text-primary"
              aria-label={row.name}
            >
              <ExternalLink size={11} />
            </a>
          )}
        </div>
        {(row.role || row.organization) && (
          <div className="truncate text-[11px] text-muted-foreground">
            {[row.role, row.organization].filter(Boolean).join(" · ")}
          </div>
        )}
        {row.location && (
          <div className="truncate text-[11px] text-muted-foreground/80">
            {row.location}
          </div>
        )}
      </div>
    </div>
  );
}

function FeedbackButtonsCell({
  row,
  onPatchRow,
}: {
  readonly row: PeopleListRow;
  readonly onPatchRow: (patch: UpdatePeopleListRowInput, label: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex items-center gap-1">
      <button
        type="button"
        aria-label={t(($) => {
          return $.people.list.feedback.like;
        })}
        onClick={() => {
          const next = row.feedback === "liked" ? "none" : "liked";
          onPatchRow({ feedback: next }, "toggle like feedback");
        }}
        className={cn(
          "rounded-md p-1 transition-colors",
          row.feedback === "liked"
            ? "bg-emerald-500/15 text-emerald-700 dark:text-emerald-400"
            : "text-muted-foreground hover:bg-muted hover:text-foreground",
        )}
      >
        <ThumbsUp size={13} />
      </button>
      <button
        type="button"
        aria-label={t(($) => {
          return $.people.list.feedback.dislike;
        })}
        onClick={() => {
          const next = row.feedback === "disliked" ? "none" : "disliked";
          onPatchRow({ feedback: next }, "toggle dislike feedback");
        }}
        className={cn(
          "rounded-md p-1 transition-colors",
          row.feedback === "disliked"
            ? "bg-destructive/15 text-destructive"
            : "text-muted-foreground hover:bg-muted hover:text-foreground",
        )}
      >
        <ThumbsDown size={13} />
      </button>
    </div>
  );
}

function DislikeReasonRow({
  row,
  totalColSpan,
  dislikeReasons,
  onPatchRow,
}: {
  readonly row: PeopleListRow;
  readonly totalColSpan: number;
  readonly dislikeReasons: readonly string[];
  readonly onPatchRow: (patch: UpdatePeopleListRowInput, label: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <tr className="bg-destructive/5">
      <td colSpan={totalColSpan} className="px-4 py-1.5">
        <div className="flex flex-wrap items-center gap-1.5 text-[11px]">
          <span className="text-muted-foreground">
            {t(($) => {
              return $.people.list.feedback.reasonPrompt;
            })}
          </span>
          {dislikeReasons.map((reason) => {
            const active = row.feedbackReason === reason;
            return (
              <button
                key={reason}
                type="button"
                onClick={() => {
                  onPatchRow(
                    { feedbackReason: active ? null : reason },
                    "set dislike reason",
                  );
                }}
                className={cn(
                  "rounded-full border px-2 py-0.5 transition-colors",
                  active
                    ? "border-destructive bg-destructive/15 text-destructive"
                    : "border-border/70 bg-background text-muted-foreground hover:text-foreground",
                )}
              >
                {reason}
              </button>
            );
          })}
        </div>
      </td>
    </tr>
  );
}

function PeopleListRowGroup({
  row,
  visibleColumns,
  expanded,
  notesValue,
  notesSaved,
  dislikeReasons,
  onToggleExpand,
  onPatchRow,
  onNotesChange,
  onSaveNotes,
}: {
  readonly row: PeopleListRow;
  readonly visibleColumns: readonly PeopleListColumn[];
  readonly expanded: boolean;
  readonly notesValue: string;
  readonly notesSaved: boolean;
  readonly dislikeReasons: readonly string[];
  readonly onToggleExpand: () => void;
  readonly onPatchRow: (patch: UpdatePeopleListRowInput, label: string) => void;
  readonly onNotesChange: (value: string) => void;
  readonly onSaveNotes: () => void;
}) {
  const totalColSpan = 4 + visibleColumns.length;

  return (
    <tbody className="divide-y divide-border/50">
      <tr
        className={cn(
          "transition-colors hover:bg-muted/20",
          row.feedback === "disliked" && "opacity-60",
          row.isSelected && "bg-primary/5",
        )}
      >
        <td className="px-3 py-2.5 align-top">
          <Checkbox
            checked={row.isSelected}
            aria-label={row.name}
            onCheckedChange={(checked) => {
              onPatchRow({ isSelected: checked === true }, "toggle row selection");
            }}
          />
        </td>
        <td className="px-3 py-2.5 align-top">
          <PersonIdentityCell
            row={row}
            expanded={expanded}
            onToggleExpand={onToggleExpand}
          />
        </td>
        <td className="px-2 py-2.5 align-top">
          <FeedbackButtonsCell row={row} onPatchRow={onPatchRow} />
        </td>
        <td className="px-3 py-2.5 align-top">
          {row.email ? (
            <div className="space-y-1">
              <div className="truncate max-w-[180px] text-foreground">
                {row.email}
              </div>
              <EmailStatusBadge status={row.emailStatus} />
            </div>
          ) : (
            <span className="text-muted-foreground">—</span>
          )}
        </td>
        {visibleColumns.map((col) => {
          return (
            <td key={col.key} className="px-3 py-2.5 align-top">
              <DynamicCell column={col} value={row.fields[col.key]} />
            </td>
          );
        })}
      </tr>

      {row.feedback === "disliked" && (
        <DislikeReasonRow
          row={row}
          totalColSpan={totalColSpan}
          dislikeReasons={dislikeReasons}
          onPatchRow={onPatchRow}
        />
      )}

      {expanded && (
        <tr>
          <td colSpan={totalColSpan} className="p-0">
            <RowDetailDrawer
              row={row}
              notesValue={notesValue}
              saved={notesSaved}
              onNotesChange={onNotesChange}
              onSaveNotes={onSaveNotes}
            />
          </td>
        </tr>
      )}
    </tbody>
  );
}

function PeopleListTableHead({
  visibleColumns,
  allVisibleSelected,
  onToggleSelectAll,
  onToggleSort,
}: {
  readonly visibleColumns: readonly PeopleListColumn[];
  readonly allVisibleSelected: boolean;
  readonly onToggleSelectAll: (checked: boolean) => void;
  readonly onToggleSort: (key: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <thead className="sticky top-0 z-10 border-b border-border/70 bg-muted/40 backdrop-blur-sm">
      <tr>
        <th className="w-9 px-3 py-2">
          <Checkbox
            checked={allVisibleSelected}
            aria-label={
              allVisibleSelected
                ? t(($) => {
                    return $.people.list.actions.deselectAll;
                  })
                : t(($) => {
                    return $.people.list.actions.selectAll;
                  })
            }
            onCheckedChange={(checked) => {
              onToggleSelectAll(checked === true);
            }}
          />
        </th>
        <th className="min-w-[200px] px-3 py-2 font-medium text-muted-foreground">
          {t(($) => {
            return $.people.list.columns.person;
          })}
        </th>
        <th className="w-[100px] px-2 py-2 font-medium text-muted-foreground">
          {t(($) => {
            return $.people.list.columns.feedback;
          })}
        </th>
        <th className="min-w-[160px] px-3 py-2 font-medium text-muted-foreground">
          {t(($) => {
            return $.people.list.columns.email;
          })}
        </th>
        {visibleColumns.map((col) => {
          return (
            <th
              key={col.key}
              className="min-w-[120px] px-3 py-2 font-medium text-muted-foreground"
            >
              {col.sortable ? (
                <button
                  type="button"
                  onClick={() => {
                    onToggleSort(col.key);
                  }}
                  className="inline-flex items-center gap-1 hover:text-foreground"
                >
                  <span>{col.label}</span>
                  <ArrowUpDown size={11} />
                </button>
              ) : (
                col.label
              )}
            </th>
          );
        })}
      </tr>
    </thead>
  );
}

function PeopleListTable({
  filteredRows,
  visibleColumns,
  signals,
}: {
  readonly filteredRows: readonly PeopleListRow[];
  readonly visibleColumns: readonly PeopleListColumn[];
  readonly signals: PeopleListSignals;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const expandedRowId = useGet(signals.expandedRowId$);
  const notesDraftByRow = useGet(signals.notesDraftByRow$);
  const savedNotesRowId = useGet(signals.savedNotesRowId$);
  const toggleSort = useSet(signals.toggleSort$);
  const toggleExpandedRow = useSet(signals.toggleExpandedRow$);
  const setNotesDraft = useSet(signals.setNotesDraft$);
  const markNotesSaved = useSet(signals.markNotesSaved$);
  const updateRow = useSet(signals.updateRow$);
  const batchSelect = useSet(signals.batchSelect$);

  const dislikeReasons = [
    t(($) => {
      return $.people.list.feedback.reasons.wrongSeniority;
    }),
    t(($) => {
      return $.people.list.feedback.reasons.wrongIndustry;
    }),
    t(($) => {
      return $.people.list.feedback.reasons.wrongSize;
    }),
    t(($) => {
      return $.people.list.feedback.reasons.irrelevant;
    }),
  ];

  const allVisibleSelected =
    filteredRows.length > 0 &&
    filteredRows.every((row) => {
      return row.isSelected;
    });

  if (filteredRows.length === 0) {
    return (
      <div className="flex h-40 items-center justify-center text-sm text-muted-foreground">
        {t(($) => {
          return $.people.list.empty;
        })}
      </div>
    );
  }

  return (
    <table className="w-full border-collapse text-left text-xs">
      <PeopleListTableHead
        visibleColumns={visibleColumns}
        allVisibleSelected={allVisibleSelected}
        onToggleSelectAll={(checked) => {
          detach(
            batchSelect(
              filteredRows.map((r) => {
                return r.id;
              }),
              checked,
              pageSignal,
            ),
            Reason.DomCallback,
            "batch select people rows",
          );
        }}
        onToggleSort={toggleSort}
      />
      {filteredRows.map((row) => {
        const notesValue = notesDraftByRow[row.id] ?? row.userNotes ?? "";
        return (
          <PeopleListRowGroup
            key={row.id}
            row={row}
            visibleColumns={visibleColumns}
            expanded={expandedRowId === row.id}
            notesValue={notesValue}
            notesSaved={savedNotesRowId === row.id}
            dislikeReasons={dislikeReasons}
            onToggleExpand={() => {
              toggleExpandedRow(row.id);
            }}
            onPatchRow={(patch, label) => {
              detach(
                updateRow(row.id, patch, pageSignal),
                Reason.DomCallback,
                label,
              );
            }}
            onNotesChange={(value) => {
              setNotesDraft(row.id, value);
            }}
            onSaveNotes={() => {
              detach(
                updateRow(
                  row.id,
                  { userNotes: notesValue || null },
                  pageSignal,
                ),
                Reason.DomCallback,
                "save row notes",
              );
              markNotesSaved(row.id);
            }}
          />
        );
      })}
    </table>
  );
}

function PeopleListFooter({
  list,
  busy,
  standalone,
  onRefine,
  onDraftOutreach,
}: {
  readonly list: PeopleListDetail;
  readonly busy: boolean;
  readonly standalone: boolean;
  readonly onRefine: () => void;
  readonly onDraftOutreach: () => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="flex shrink-0 flex-wrap items-center justify-between gap-2 border-t border-border/60 bg-card px-4 py-2.5">
      <span className="text-xs text-muted-foreground tabular-nums">
        {list.selectedCount > 0
          ? t(
              ($) => {
                return $.people.list.actions.selectedSummary;
              },
              { count: list.selectedCount },
            )
          : t(($) => {
              return $.people.list.actions.selectHint;
            })}
      </span>

      <div className="flex flex-wrap items-center gap-2">
        {!standalone && (list.likedCount > 0 || list.dislikedCount > 0) && (
          <Button
            type="button"
            variant="outline"
            size="sm"
            disabled={busy}
            onClick={onRefine}
          >
            <Sparkles size={13} />
            {t(($) => {
              return $.people.list.actions.refine;
            })}
          </Button>
        )}
        {!standalone && (
          <Button
            type="button"
            size="sm"
            disabled={busy || list.selectedCount === 0}
            onClick={onDraftOutreach}
          >
            <Mail size={13} />
            {t(
              ($) => {
                return $.people.list.actions.draftOutreach;
              },
              { count: list.selectedCount },
            )}
          </Button>
        )}
      </div>
    </div>
  );
}

function buildOutreachPrompt(list: PeopleListDetail): string | null {
  const selected = list.rows.filter((row) => {
    return row.isSelected;
  });
  if (selected.length === 0) {
    return null;
  }
  const names = selected
    .map((row) => {
      return `${row.name}${row.organization ? ` (${row.organization})` : ""}`;
    })
    .join(", ");
  return `Draft personalized outreach emails ONLY for the ${selected.length} selected people in list "${list.title}" (listId: ${list.id}): ${names}. Do not include unselected or disliked rows.`;
}

function buildRefinePrompt(list: PeopleListDetail): string {
  return `Please inspect my latest feedback on people list "${list.title}" (listId: ${list.id}) using \`okou people list get ${list.id} --json\`. Keep all ${list.likedCount} liked people, replace the ${list.dislikedCount} disliked people taking their dislike reasons into account, and upsert the refined matches.`;
}

function exportVisibleOrSelectedCsv(
  list: PeopleListDetail,
  filteredRows: readonly PeopleListRow[],
): void {
  const selected = list.rows.filter((row) => {
    return row.isSelected;
  });
  const exportRows =
    selected.length > 0
      ? selected
      : filteredRows.filter((row) => {
          return row.feedback !== "disliked";
        });
  downloadPeopleCsv(list, exportRows);
}

function PeopleListBody({
  signals,
  list,
  loading,
  fullscreen,
  standalone,
  onClose,
  onToggleFullscreen,
}: {
  readonly signals: PeopleListSignals;
  readonly list: PeopleListDetail | null | undefined;
  readonly loading: boolean;
  readonly fullscreen: boolean;
  readonly standalone: boolean;
  readonly onClose?: () => void;
  readonly onToggleFullscreen?: () => void;
}) {
  const { t } = useTranslation();
  const pageSignal = useGet(pageSignal$);
  const busy = useGet(signals.busy$);
  const error = useGet(signals.error$);
  const tab = useGet(signals.tab$);
  const search = useGet(signals.search$);
  const sort = useGet(signals.sort$);
  const setTab = useSet(signals.setTab$);
  const setSearch = useSet(signals.setSearch$);
  const sendThreadPrompt = useSet(signals.sendThreadPrompt$);
  const refresh = useSet(signals.refresh$);

  const visibleColumns = list
    ? list.columns.filter((col) => {
        return col.visible !== false;
      })
    : [];
  const filteredRows = list
    ? filterAndSortRows(list.rows, tab, search, sort)
    : [];

  return (
    <div className="flex h-full min-h-0 w-full flex-col bg-background">
      <PeopleListHeader
        list={list}
        fullscreen={fullscreen}
        onRefresh={refresh}
        onExportCsv={() => {
          if (list) {
            exportVisibleOrSelectedCsv(list, filteredRows);
          }
        }}
        onToggleFullscreen={onToggleFullscreen}
        onClose={onClose}
      />

      {loading && list === undefined ? (
        <div className="space-y-3 p-4">
          <Skeleton className="h-9 w-full rounded-lg" />
          <Skeleton className="h-14 w-full rounded-lg" />
          <Skeleton className="h-14 w-full rounded-lg" />
          <Skeleton className="h-14 w-full rounded-lg" />
        </div>
      ) : !list ? (
        <div className="flex flex-1 items-center justify-center p-6 text-sm text-muted-foreground">
          {t(($) => {
            return $.people.list.unavailable;
          })}
        </div>
      ) : (
        <>
          <PeopleListToolbar
            list={list}
            tab={tab}
            search={search}
            onTabChange={setTab}
            onSearchChange={setSearch}
          />
          {error && (
            <div
              role="alert"
              className="shrink-0 border-b border-destructive/30 bg-destructive/10 px-4 py-2 text-xs text-destructive"
            >
              {error}
            </div>
          )}
          <div className="min-h-0 flex-1 overflow-auto">
            <PeopleListTable
              filteredRows={filteredRows}
              visibleColumns={visibleColumns}
              signals={signals}
            />
          </div>
          <PeopleListFooter
            list={list}
            busy={busy}
            standalone={standalone}
            onRefine={() => {
              detach(
                sendThreadPrompt(buildRefinePrompt(list), pageSignal),
                Reason.DomCallback,
                "refine people list with feedback",
              );
            }}
            onDraftOutreach={() => {
              const prompt = buildOutreachPrompt(list);
              if (prompt) {
                detach(
                  sendThreadPrompt(prompt, pageSignal),
                  Reason.DomCallback,
                  "draft outreach for selected people",
                );
              }
            }}
          />
        </>
      )}
    </div>
  );
}

export function PeopleListPanel({
  signals,
  onClose,
  fullscreen = false,
  onToggleFullscreen,
  standalone = false,
}: {
  readonly signals: PeopleListSignals;
  readonly onClose?: () => void;
  readonly fullscreen?: boolean;
  readonly onToggleFullscreen?: () => void;
  readonly standalone?: boolean;
}) {
  const { t } = useTranslation();
  const listLoadable = useLastLoadable(signals.list$);
  const list = listLoadable.state === "hasData" ? listLoadable.data : undefined;

  const content = (
    <PeopleListBody
      signals={signals}
      list={list}
      loading={listLoadable.state === "loading"}
      fullscreen={fullscreen}
      standalone={standalone}
      onClose={onClose}
      onToggleFullscreen={onToggleFullscreen}
    />
  );

  if (standalone) {
    return (
      <div
        data-testid="people-list-panel"
        className="flex h-full min-h-0 w-full flex-col"
      >
        {content}
      </div>
    );
  }

  return (
    <FullscreenPanel
      as="aside"
      fullscreen={fullscreen}
      className={
        fullscreen ? "h-viewport max-h-viewport min-h-viewport" : undefined
      }
      aria-label={
        list?.title ??
        t(($) => {
          return $.people.list.badge;
        })
      }
      data-testid="people-list-panel"
    >
      {content}
    </FullscreenPanel>
  );
}
