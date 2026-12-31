import type { FormEvent } from "react";
import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  cn,
  Dialog,
  DialogBody,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  Input,
  Radio,
  RadioGroup,
  surfaceVariants,
} from "@okouai/ui";
import { Download, Laptop, Plus, RotateCw } from "lucide-react";
import { agentNames } from "../../signals/agent-catalog.ts";
import { localAgent } from "@okouai/core/node-tunnel/agent";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  closeDeveloperSessionSetup$,
  continueWithDeveloperSession$,
  createDeveloperSession$,
  creatingDeveloperSession$,
  developerGuide$,
  developerSessions$,
  developerTarget$,
  newSessionName$,
  retryDeveloperSessions$,
  selectDeveloperSession$,
  selectedDeveloperComputer$,
  selectedDeveloperSession$,
  sessionSetup,
  typedSessionName$,
  typeSessionName$,
} from "../../signals/onboarding/developer-guide.ts";
import { ConnectorEntryStatus } from "../okou-page/components/settings/connector-entry-card.tsx";
import {
  AgentIcon,
  Status,
  WorkingFolder,
} from "../okou-page/remote-agent.tsx";
import { GuideLoading } from "./developer-computers.tsx";
import { GuideCard, GuideLayout } from "./developer-guide-parts.tsx";
import { GuidePreview, TaskScene } from "./developer-guide-visual.tsx";

type Agent = (typeof localAgent.options)[number];

function AgentOption({
  agent,
  selected,
}: {
  readonly agent: Agent;
  readonly selected: boolean;
}) {
  const { t } = useTranslation();
  const { agents, installation, checking, canInstall } = useGet(
    sessionSetup.view$,
  );
  const install = useSet(sessionSetup.requestInstall$);
  const installed = agents.includes(agent);
  const status =
    installation && installation.agent === agent
      ? installation.status
      : undefined;
  const Option = installed ? "label" : "div";
  return (
    <Option
      className={cn(
        surfaceVariants({ radius: "compact", interactive: installed }),
        "flex min-h-14 min-w-0 cursor-default items-center gap-3 px-3 py-2 has-focus-visible:ring-2 has-focus-visible:ring-ring sm:min-h-36 sm:flex-col sm:justify-between sm:py-4",
        selected && "border-primary bg-primary-0 dark:bg-brand-subtle",
      )}
    >
      <span className={installed ? undefined : "opacity-60"}>
        <AgentIcon agent={agent} size={28} />
      </span>
      <span className="min-w-0 flex-1 text-sm font-medium sm:flex-none">
        {agentNames[agent]}
      </span>
      {installed ? (
        <span className="grid h-8 place-items-center">
          <Radio value={agent} />
        </span>
      ) : (
        <Button
          type="button"
          size="sm"
          variant="neutral"
          disabled={
            !canInstall || checking || installation?.status === "pending"
          }
          pending={status === "pending"}
          aria-label={t(
            ($) => {
              return $.localAgent.installAgent;
            },
            { agent: agentNames[agent] },
          )}
          onClick={() => {
            install(agent);
          }}
        >
          {status === "failed" ? <RotateCw /> : <Download />}
          {t(($) => {
            return status === "failed"
              ? $.remoteDevices.retry
              : $.localAgent.installButton;
          })}
        </Button>
      )}
    </Option>
  );
}

function SessionFields({ connectionId }: { readonly connectionId: string }) {
  const { t } = useTranslation();
  const typed = useGet(typedSessionName$);
  const type = useSet(typeSessionName$);
  const suggested = useGet(sessionSetup.defaultName$);
  const { error } = useGet(newSessionName$);
  return (
    <>
      <WorkingFolder panel={sessionSetup} connectionId={connectionId} />
      <div className="grid gap-1.5 text-sm">
        <label htmlFor="guide-session-name">
          {t(($) => {
            return $.localAgent.name;
          })}
        </label>
        <Input
          id="guide-session-name"
          value={typed}
          placeholder={
            suggested ||
            t(($) => {
              return $.onboarding.developer.session.optional;
            })
          }
          autoComplete="off"
          maxLength={32}
          aria-invalid={error !== null}
          aria-describedby={error ? "guide-session-error" : undefined}
          onChange={(event) => {
            type(event.target.value);
          }}
        />
        {error && (
          <p
            id="guide-session-error"
            role="alert"
            className="text-xs leading-5 text-destructive"
          >
            {t(($) => {
              return $.onboarding.developer.session[error];
            })}
          </p>
        )}
      </div>
    </>
  );
}

function SessionForm({
  connectionId,
  onClose,
}: {
  readonly connectionId: string;
  readonly onClose: () => void;
}) {
  const { t } = useTranslation();
  const { agents, installation, canInstall, checking } = useGet(
    sessionSetup.view$,
  );
  const dialog = useGet(sessionSetup.dialog$);
  const choose = useSet(sessionSetup.chooseAgent$);
  const check = useSet(sessionSetup.checkAgents$);
  const send = useSet(sessionSetup.action$);
  const cwd = useGet(sessionSetup.cwd$);
  const { name, error } = useGet(newSessionName$);
  const agent = agents.find((item) => {
    return item === dialog?.agent;
  });
  const start = (event: FormEvent) => {
    event.preventDefault();
    if (agent && name && !error) {
      send({ type: "start", agent, name, cwd });
    }
  };
  return (
    <form className="flex flex-col gap-4" onSubmit={start}>
      <DialogBody className="grid gap-4">
        <RadioGroup
          value={agent ?? ""}
          aria-label={t(($) => {
            return $.localAgent.title;
          })}
          onValueChange={(value) => {
            const next = agents.find((item) => {
              return item === value;
            });
            if (next) {
              choose(next);
            }
          }}
          className="grid gap-2 sm:grid-cols-3 sm:gap-3"
        >
          {localAgent.options.map((option) => {
            return (
              <AgentOption
                key={option}
                agent={option}
                selected={option === agent}
              />
            );
          })}
        </RadioGroup>
        {installation?.status === "failed" && (
          <p role="alert" className="text-sm text-destructive">
            {t(($) => {
              return $.localAgent.installFailed;
            })}
          </p>
        )}
        {agents.length === 0 && !canInstall && (
          <div className="flex flex-wrap items-center gap-2 text-sm text-muted-foreground">
            {t(($) => {
              return $.localAgent.install;
            })}
            <Button
              type="button"
              size="sm"
              variant="neutral"
              pending={checking}
              onClick={check}
            >
              {t(($) => {
                return $.localAgent.check;
              })}
            </Button>
          </div>
        )}
        {agents.length > 0 && <SessionFields connectionId={connectionId} />}
      </DialogBody>
      <DialogFooter>
        <Button type="button" variant="outline" onClick={onClose}>
          {t(($) => {
            return $.remoteDevices.cancel;
          })}
        </Button>
        <Button
          type="submit"
          disabled={!agent || !cwd || !name || error !== null}
        >
          {t(($) => {
            return $.localAgent.start;
          })}
        </Button>
      </DialogFooter>
    </form>
  );
}

function SessionDialog({
  connectionId,
  computer,
}: {
  readonly connectionId: string;
  readonly computer: string;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const open = useGet(creatingDeveloperSession$);
  const close = useSet(closeDeveloperSessionSetup$);
  const create = useSet(createDeveloperSession$);
  const { phase, agents } = useGet(sessionSetup.view$);
  const waiting = phase === "connecting" || phase === "pending";
  const failure =
    phase === "denied"
      ? t(($) => {
          return $.webTerminal.denied;
        })
      : phase === "disconnected"
        ? t(($) => {
            return $.webTerminal.disconnected;
          })
        : t(($) => {
            return $.localAgent.unavailable;
          });
  return (
    <Dialog
      open={open}
      onOpenChange={(next) => {
        if (!next) {
          close();
        }
      }}
    >
      <DialogContent maxWidth={560} hideWhenNestedOpen>
        <DialogHeader>
          <DialogTitle>
            {t(($) => {
              return $.onboarding.developer.session.start;
            })}
          </DialogTitle>
          <DialogDescription>
            {agents.length || waiting
              ? t(
                  ($) => {
                    return $.localAgent.choose;
                  },
                  { computer },
                )
              : t(
                  ($) => {
                    return $.onboarding.developer.session.install;
                  },
                  { name: computer },
                )}
          </DialogDescription>
        </DialogHeader>
        {phase === "empty" ? (
          <SessionForm connectionId={connectionId} onClose={close} />
        ) : waiting ? (
          <GuideLoading />
        ) : (
          <>
            <p role="alert" className="text-sm text-muted-foreground">
              {failure}
            </p>
            <DialogFooter>
              <Button
                variant="neutral"
                onClick={() => {
                  detach(create(signal), Reason.DomCallback);
                }}
              >
                {t(($) => {
                  return $.remoteDevices.retry;
                })}
              </Button>
            </DialogFooter>
          </>
        )}
      </DialogContent>
    </Dialog>
  );
}

function EmptySessions({ onCreate }: { readonly onCreate: () => void }) {
  const { t } = useTranslation();
  return (
    <div className="grid justify-items-center gap-5 pt-4 pb-2 text-center">
      <div aria-hidden className="relative h-28 w-48">
        <GuidePreview
          kind="agent"
          className="absolute top-0 left-0 w-32 opacity-60"
        />
        <GuidePreview kind="agent" className="absolute right-0 bottom-0 w-36" />
      </div>
      <div className="grid gap-1.5">
        <h2 className="text-lg leading-6 font-medium">
          {t(($) => {
            return $.onboarding.developer.session.empty;
          })}
        </h2>
        <p className="max-w-80 text-sm leading-5 text-pretty text-muted-foreground">
          {t(($) => {
            return $.onboarding.developer.session.emptyHint;
          })}
        </p>
      </div>
      <Button onClick={onCreate}>
        <Plus aria-hidden />
        {t(($) => {
          return $.onboarding.developer.session.start;
        })}
      </Button>
    </div>
  );
}

function SessionList({ selected }: { readonly selected: string | undefined }) {
  const { t } = useTranslation();
  const sessions = useLastLoadable(developerSessions$);
  const select = useSet(selectDeveloperSession$);
  const rows = sessions.state === "hasData" ? sessions.data.rows : [];
  return (
    <RadioGroup
      value={selected ?? ""}
      aria-label={t(($) => {
        return $.remoteDevices.localAgents;
      })}
      onValueChange={(value) => {
        const row = rows.find((item) => {
          return item.instanceId === value;
        });
        if (row) {
          select(row);
        }
      }}
      className="grid gap-3"
    >
      {rows.map((row) => {
        return (
          <label
            key={row.instanceId}
            className={cn(
              surfaceVariants({ radius: "compact", interactive: true }),
              "flex min-w-0 cursor-default items-center gap-3 p-3 has-focus-visible:ring-2 has-focus-visible:ring-ring sm:gap-4 sm:px-4",
              row.instanceId === selected &&
                "border-primary bg-primary-0 dark:bg-brand-subtle",
            )}
          >
            <AgentIcon agent={row.agent} size={28} />
            <span className="grid min-w-0 flex-1 gap-1">
              <span className="flex min-w-0 items-center gap-3">
                <span
                  className="truncate text-base leading-5 font-medium"
                  dir="auto"
                >
                  {row.name}
                </span>
                <Status session={row} />
              </span>
              <span
                className="truncate text-sm leading-5 text-muted-foreground"
                dir="auto"
              >
                {row.folderLabel}
              </span>
            </span>
            <Radio value={row.instanceId} />
          </label>
        );
      })}
    </RadioGroup>
  );
}

function SessionsCard({
  computer,
  onCreate,
  selected,
}: {
  readonly computer: string;
  readonly onCreate: () => void;
  readonly selected: string | undefined;
}) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const sessions = useLastLoadable(developerSessions$);
  const online = useLastLoadable(selectedDeveloperComputer$);
  const retry = useSet(retryDeveloperSessions$);
  const status =
    sessions.state === "hasData" ? sessions.data.status : "subscribing";
  const rows = sessions.state === "hasData" ? sessions.data.rows : [];
  return (
    <GuideCard className="gap-4">
      <div className="flex min-h-8 items-center gap-3">
        <Laptop aria-hidden className="size-5 shrink-0" />
        <span className="min-w-0 text-sm font-medium wrap-anywhere">
          {computer}
        </span>
        {online.state === "hasData" && online.data && (
          <ConnectorEntryStatus
            tone="success"
            className="shrink-0 text-xs text-muted-foreground"
            label={t(($) => {
              return $.remoteDevices.online;
            })}
          />
        )}
        {rows.length > 0 && (
          <Button
            size="sm"
            variant="neutral"
            className="ml-auto shrink-0"
            onClick={onCreate}
          >
            <Plus aria-hidden />
            {t(($) => {
              return $.localAgent.create;
            })}
          </Button>
        )}
      </div>
      {status === "subscribing" ? (
        <GuideLoading />
      ) : status !== "ready" ? (
        <div className="grid justify-items-start gap-3 text-sm text-muted-foreground">
          <p role="alert">
            {t(($) => {
              return $.onboarding.developer.session.failed;
            })}
          </p>
          <Button
            variant="neutral"
            onClick={() => {
              detach(retry(signal), Reason.DomCallback);
            }}
          >
            {t(($) => {
              return status === "verify"
                ? $.localAgent.home.verify
                : $.remoteDevices.retry;
            })}
          </Button>
        </div>
      ) : rows.length === 0 ? (
        <EmptySessions onCreate={onCreate} />
      ) : (
        <SessionList selected={selected} />
      )}
    </GuideCard>
  );
}

export function DeveloperSessionStep() {
  const { t } = useTranslation();
  const { client: key, self } = useGet(developerGuide$);
  const { computer } = useGet(developerTarget$);
  const signal = useGet(pageSignal$);
  const sessions = useLastLoadable(developerSessions$);
  const chosen = useLastLoadable(selectedDeveloperSession$);
  const proceed = useSet(continueWithDeveloperSession$);
  const create = useSet(createDeveloperSession$);
  const selected = chosen.state === "hasData" ? chosen.data : undefined;
  const ready = sessions.state === "hasData" ? sessions.data : undefined;
  const empty = ready?.status === "ready" && ready.rows.length === 0;
  const name = computer?.name ?? "";
  const client = t(($) => {
    return $.onboarding.developer.clients[key];
  });
  const onCreate = () => {
    detach(create(signal), Reason.DomCallback);
  };
  return (
    <GuideLayout
      title={t(($) => {
        return empty
          ? $.onboarding.developer.session.first
          : $.onboarding.developer.session.title;
      })}
      hint={t(
        ($) => {
          return empty
            ? $.onboarding.developer.session.firstHint
            : self
              ? $.onboarding.developer.session.hint
              : $.onboarding.developer.session.agentHint;
        },
        { client, name },
      )}
      illustration={<TaskScene />}
      primary={
        ready?.rows.length
          ? {
              label: t(($) => {
                return self
                  ? $.onboarding.developer.session.open
                  : $.onboarding.developer.getPrompt;
              }),
              disabled: !selected,
              finish: self ? "panel" : undefined,
              onClick: () => {
                if (selected) {
                  proceed(selected);
                }
              },
            }
          : undefined
      }
    >
      <SessionsCard
        computer={name}
        selected={selected?.instanceId}
        onCreate={onCreate}
      />
      <DeveloperSessionDialog computer={name} />
    </GuideLayout>
  );
}

function DeveloperSessionDialog({ computer }: { readonly computer: string }) {
  const chosen = useLastLoadable(selectedDeveloperComputer$);
  const connection = chosen.state === "hasData" ? chosen.data : undefined;
  return connection ? (
    <SessionDialog
      connectionId={connection.connection.id}
      computer={computer}
    />
  ) : null;
}
