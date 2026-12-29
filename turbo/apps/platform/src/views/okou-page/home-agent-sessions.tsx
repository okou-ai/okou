import { detach, Reason } from "../../signals/utils.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import type { ReactNode } from "react";
import { useGet, useLastResolved, useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { useTranslation } from "react-i18next";
import {
  ChevronDown,
  ChevronRight,
  ChevronUp,
  CircleAlert,
  Ellipsis,
  LayoutGrid,
  Monitor,
  RotateCw,
  Search,
} from "lucide-react";
import {
  Button,
  cn,
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
  DialogBody,
  DialogFooter,
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
  Input,
} from "@okouai/ui";
import { FeatureSwitchKey } from "@okouai/core/feature-switch-key";
import { featureSwitches$ } from "../../signals/external/feature-switch.ts";
import { developerGuideVisible$ } from "../../signals/onboarding/onboarding-computer.ts";
import { pathname$ } from "../../signals/route.ts";
import {
  catalogPairDialog$,
  homeCatalog$,
  openCatalogSession$,
  holdCatalogOrder$,
  expandCatalog$,
  setCatalogSearch$,
  exploreCapabilities$,
  pairCatalog$,
  saveCatalogPair$,
  retryCatalog$,
} from "../../signals/agent-catalog.ts";
import { AgentIcon, Status } from "./remote-agent.tsx";

function PairComputer() {
  const signal = useViewSignal();
  const { t } = useTranslation();
  const dialog = useGet(catalogPairDialog$);
  const [, close] = useLoadableSet(pairCatalog$);
  const [saved, save] = useLoadableSet(saveCatalogPair$);
  if (!dialog) {
    return null;
  }
  const { paired, host, code, name } = dialog;
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          detach(close(undefined, signal), Reason.DomCallback);
        }
      }}
    >
      <DialogContent
        maxWidth="sm"
        contentClassName="ph-no-capture min-w-0 grid-cols-1"
      >
        <DialogHeader>
          <DialogTitle>
            {paired
              ? t(($) => {
                  return $.localAgent.home.manage;
                })
              : t(($) => {
                  return $.localAgent.home.pair;
                })}{" "}
            · {name}
          </DialogTitle>
          <DialogDescription>
            {paired
              ? t(($) => {
                  return $.localAgent.home.revokeHelp;
                })
              : t(($) => {
                  return $.localAgent.home.instructions;
                })}
          </DialogDescription>
        </DialogHeader>
        <form
          onSubmit={(event) => {
            event.preventDefault();
            detach(
              save(
                String(
                  new FormData(event.currentTarget).get("publicKey") ?? "",
                ),
                signal,
              ),
              Reason.DomCallback,
            );
          }}
        >
          <DialogBody className="grid min-w-0 gap-3">
            <code className="rounded-lg bg-muted p-3 text-xs break-all select-all">{`okou-node agent-pair ${host} ${code}${paired ? " --revoke" : ""}`}</code>
            {!paired && (
              <Input
                name="publicKey"
                autoComplete="off"
                required
                aria-label={t(($) => {
                  return $.localAgent.home.key;
                })}
                placeholder={t(($) => {
                  return $.localAgent.home.key;
                })}
              />
            )}
            {saved.state === "hasError" && (
              <p role="alert" className="text-sm text-destructive">
                {t(($) => {
                  return $.localAgent.home.invalid;
                })}
              </p>
            )}
          </DialogBody>
          <DialogFooter>
            <Button disabled={saved.state === "loading"} type="submit">
              {paired
                ? t(($) => {
                    return $.localAgent.home.forget;
                  })
                : t(($) => {
                    return $.localAgent.home.pair;
                  })}
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

export function HomeAgentSessions({
  children,
}: {
  readonly children: ReactNode;
}) {
  const enabled =
    useLastResolved(featureSwitches$)?.[FeatureSwitchKey.LocalCodingAgents] ===
    true;
  const root = useGet(pathname$) === "/";
  const guide = useGet(developerGuideVisible$);
  if (!enabled || !root || guide) {
    return children;
  }
  return <SessionList>{children}</SessionList>;
}

function SessionList({ children }: { readonly children: ReactNode }) {
  const { t } = useTranslation();
  const directory = useGet(homeCatalog$);
  const search = useSet(setCatalogSearch$);
  if (!directory) {
    return children;
  }
  const { hosts, live, total, expanded, idle, pending, exploring, query } =
    directory;
  const incomplete = live < hosts.length;
  const compact = !expanded && (idle || !total);
  if (!total && !incomplete && !expanded) {
    return children;
  }
  return (
    <>
      <section
        className="ph-no-capture @container flex min-w-0 flex-col gap-2"
        aria-label={t(($) => {
          return $.localAgent.home.title;
        })}
      >
        <div className="flex items-center gap-1.5">
          <div className="flex min-w-0 items-center gap-1.5">
            <h2 className="text-sm font-medium">
              {t(($) => {
                return $.localAgent.home.title;
              })}
            </h2>
            {live > 0 && (
              <span className="rounded-md bg-muted px-1.5 text-xs font-medium text-muted-foreground tabular-nums">
                {total}
              </span>
            )}
          </div>
          {pending > 0 && (
            <div className="@container/attention min-w-8 flex-1 text-xs font-medium text-amber-700 dark:text-amber-400">
              <span className="@max-[6.75rem]/attention:sr-only">
                {t(
                  ($) => {
                    return $.localAgent.home.pending;
                  },
                  { n: pending },
                )}
              </span>
              <span
                aria-hidden="true"
                className="flex items-center gap-1 @min-[6.75rem]/attention:hidden"
              >
                <CircleAlert className="size-3.5" />
                {pending}
              </span>
            </div>
          )}
          {idle && (
            <span className="text-xs text-muted-foreground">
              {t(($) => {
                return $.localAgent.idle;
              })}
            </span>
          )}
          <ListActions compact={compact} />
        </div>
        {incomplete && hosts.length > 1 && (
          <span className="text-xs text-muted-foreground">
            {t(
              ($) => {
                return $.localAgent.home.synced;
              },
              {
                n: live,
                total: hosts.length,
              },
            )}
          </span>
        )}
        {expanded && (
          <div className="relative">
            <Search className="pointer-events-none absolute top-1/2 left-3 z-10 size-4 -translate-y-1/2 text-muted-foreground" />
            <Input
              type="search"
              className="pl-9"
              value={query}
              aria-label={t(($) => {
                return $.localAgent.home.search;
              })}
              placeholder={t(($) => {
                return $.localAgent.home.search;
              })}
              onChange={(event) => {
                search(event.currentTarget.value);
              }}
            />
          </div>
        )}
        {!compact && <SessionRows />}
        <Computers />
      </section>
      {compact || exploring ? children : null}
      <PairComputer />
    </>
  );
}

function SessionRows() {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const directory = useGet(homeCatalog$);
  const hold = useSet(holdCatalogOrder$);
  const [, open] = useLoadableSet(openCatalogSession$);
  if (!directory) {
    return null;
  }
  const { expanded, keys, rows } = directory;
  return (
    <div
      className={cn(
        "divide-y divide-border/60 overflow-hidden rounded-2xl border bg-background",
        expanded && "max-h-[min(44dvh,440px)] overflow-y-auto",
      )}
      onPointerEnter={() => {
        hold(keys);
      }}
      onPointerLeave={(event) => {
        if (!event.currentTarget.matches(":focus-within")) {
          hold([]);
        }
      }}
      onFocus={() => {
        hold(keys);
      }}
      onBlur={(event) => {
        if (
          !event.currentTarget.matches(":hover") &&
          !event.currentTarget.contains(event.relatedTarget)
        ) {
          hold([]);
        }
      }}
    >
      {rows.map((row) => {
        return (
          <button
            type="button"
            key={row.key}
            className="group flex w-full min-w-0 items-center gap-3 px-4 py-3 text-left text-sm transition-colors hover:bg-muted/60 focus-visible:bg-muted focus-visible:outline-hidden"
            onClick={() => {
              detach(open(row, signal), Reason.DomCallback);
            }}
          >
            <AgentIcon agent={row.agent} />
            <span className="flex min-w-0 flex-1 flex-col gap-x-3 gap-y-0.5 @lg:flex-row @lg:items-center">
              <span className="min-w-0 truncate font-medium @lg:flex-1">
                {row.name}
              </span>
              <span className="flex min-w-0 gap-1.5 text-xs text-muted-foreground @lg:w-[46%]">
                <span className="min-w-0 truncate">{row.computer}</span>
                {row.folderLabel && (
                  <span className="min-w-0 truncate">· {row.folderLabel}</span>
                )}
              </span>
            </span>
            <span className="flex shrink-0 items-center justify-end gap-1.5 @lg:w-28">
              <span
                className={cn(
                  "size-1.5 rounded-full bg-muted-foreground/50",
                  row.state === "working" && "bg-sky-500",
                  row.state === "blocked" && "bg-amber-500",
                  row.state === "error" && "bg-destructive",
                  row.state === "done" && "bg-emerald-500",
                )}
              />
              {["blocked", "working", "idle", "error", "done"].includes(
                row.state,
              ) ? (
                <Status session={row} />
              ) : (
                <span className="text-xs text-muted-foreground">
                  {t(($) => {
                    return $.localAgent.home.unknown;
                  })}
                </span>
              )}
            </span>
            <ChevronRight className="size-4 shrink-0 text-muted-foreground/60 group-hover:text-foreground" />
          </button>
        );
      })}
      {!rows.length && (
        <p className="p-5 text-center text-sm text-muted-foreground">
          {t(($) => {
            return $.localAgent.home.noResults;
          })}
        </p>
      )}
    </div>
  );
}
function Computers() {
  const { t } = useTranslation();
  const signal = useViewSignal();
  const directory = useGet(homeCatalog$);
  const [, pair] = useLoadableSet(pairCatalog$);
  const [, retry] = useLoadableSet(retryCatalog$);
  if (!directory) {
    return null;
  }
  const { hosts } = directory;
  return (
    <>
      {hosts.map(({ id, name, reading, cached }) => {
        if (typeof reading === "object") {
          return null;
        }
        return (
          <div
            key={id}
            className="min-w-0 rounded-2xl border bg-background px-4 py-2 text-xs text-muted-foreground"
          >
            <div className="flex min-h-8 items-center justify-between gap-2">
              <div className="flex min-w-0 items-center gap-2">
                <Monitor className="size-4 shrink-0" />
                <span className="truncate text-sm font-medium text-foreground">
                  {name}
                </span>
                <span className="shrink-0">
                  {reading === "offline"
                    ? t(($) => {
                        return $.localAgent.home.offline;
                      })
                    : reading === "loading"
                      ? t(($) => {
                          return $.localAgent.home.syncing;
                        })
                      : reading === "failed"
                        ? t(($) => {
                            return $.localAgent.home.failed;
                          })
                        : null}
                </span>
              </div>
              {(reading === "failed" ||
                reading === "offline" ||
                reading === "verify") && (
                <Button
                  size="sm"
                  variant="ghost"
                  onClick={() => {
                    detach(
                      retry(reading === "verify", signal),
                      Reason.DomCallback,
                    );
                  }}
                >
                  <RotateCw />
                  {reading === "verify"
                    ? t(($) => {
                        return $.localAgent.home.verify;
                      })
                    : t(($) => {
                        return $.localAgent.home.retry;
                      })}
                </Button>
              )}
              {reading === "unpaired" && (
                <Button
                  size="sm"
                  variant="outline"
                  onClick={() => {
                    detach(pair(id, signal), Reason.DomCallback);
                  }}
                >
                  {t(($) => {
                    return $.localAgent.home.pair;
                  })}
                </Button>
              )}
            </div>
            {cached && cached.sessions.length > 0 && (
              <p className="truncate py-1">
                {t(($) => {
                  return $.localAgent.home.previous;
                })}{" "}
                ·{" "}
                {cached.sessions
                  .slice(0, 4)
                  .map((s) => {
                    return s.name;
                  })
                  .join(" · ")}
              </p>
            )}
          </div>
        );
      })}
    </>
  );
}

function ListActions({ compact }: { readonly compact: boolean }) {
  const { t } = useTranslation();
  const directory = useGet(homeCatalog$);
  const expand = useSet(expandCatalog$);
  const explore = useSet(exploreCapabilities$);
  const signal = useViewSignal();
  const [, pair] = useLoadableSet(pairCatalog$);
  if (!directory) {
    return null;
  }
  const { exploring, total, expanded, hosts } = directory;
  const paired = hosts.filter(({ reading }) => {
    return (
      typeof reading === "object" ||
      reading === "offline" ||
      reading === "failed"
    );
  });
  return (
    <div className="ml-auto flex shrink-0 items-center">
      {(total > 0 || expanded) && (
        <Button
          size="sm"
          variant="ghost"
          className="px-2"
          onClick={expand}
          aria-expanded={expanded}
        >
          <span className="@max-xs:sr-only">
            {expanded
              ? t(($) => {
                  return $.localAgent.home.less;
                })
              : t(($) => {
                  return $.localAgent.home.all;
                })}
          </span>
          {expanded ? (
            <ChevronUp className="@xs:hidden @md:block" />
          ) : (
            <ChevronDown className="@xs:hidden @md:block" />
          )}
        </Button>
      )}
      {(!compact || paired.length > 0) && (
        <DropdownMenu>
          <DropdownMenuTrigger
            render={
              <Button
                size="icon-sm"
                variant="quiet"
                aria-label={t(($) => {
                  return $.settings.shared.moreOptions;
                })}
              />
            }
          >
            <Ellipsis />
          </DropdownMenuTrigger>
          <DropdownMenuContent align="end" className="ph-no-capture max-w-72">
            {!compact && (
              <DropdownMenuItem onClick={explore}>
                <LayoutGrid />
                {exploring
                  ? t(($) => {
                      return $.localAgent.home.hide;
                    })
                  : t(($) => {
                      return $.localAgent.home.explore;
                    })}
              </DropdownMenuItem>
            )}
            {!compact && paired.length > 0 && <DropdownMenuSeparator />}
            {paired.map(({ id, name }) => {
              return (
                <DropdownMenuItem
                  key={id}
                  onClick={() => {
                    detach(pair(id, signal), Reason.DomCallback);
                  }}
                >
                  <Monitor />
                  {t(($) => {
                    return $.localAgent.home.manage;
                  })}
                  <span className="ml-auto truncate text-muted-foreground">
                    {name}
                  </span>
                </DropdownMenuItem>
              );
            })}
          </DropdownMenuContent>
        </DropdownMenu>
      )}
    </div>
  );
}
