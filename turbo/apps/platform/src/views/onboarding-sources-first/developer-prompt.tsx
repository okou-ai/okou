import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  CopyButton,
  Dialog,
  DialogContent,
  DialogDescription,
  DialogHeader,
  DialogTitle,
  Tabs,
  TabsList,
  TabsTrigger,
} from "@okouai/ui";
import { toast } from "@okouai/ui/components/ui/sonner";
import { Check, Copy } from "lucide-react";
import { agentNames } from "../../signals/agent-catalog.ts";
import { reloadBuiltinConnectors$ } from "../../signals/external/connectors.ts";
import {
  chooseDeveloperApp$,
  markPromptCopied$,
  developerApps,
  developerConnectors$,
  developerGuide$,
  developerTarget$,
  promptCopied$,
  selectedTask$,
  selectTask$,
  type DeveloperApp,
} from "../../signals/onboarding/developer-guide.ts";
import { OnboardingConnectorSetup } from "../onboarding/onboarding-connectors.tsx";
import { ConnectorEntryStatus } from "../okou-page/components/settings/connector-entry-card.tsx";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { GuideLoading } from "./developer-computers.tsx";
import { GuideCard, GuideLayout, GuideRow } from "./developer-guide-parts.tsx";
import { ClientMark, TaskScene } from "./developer-guide-visual.tsx";
import { stepSurface } from "./onboarding-step-parts.tsx";

const taskExamples = {
  computer: ["disk", "build", "activity"],
  session: ["session"],
  github: ["reviews", "checks"],
  slack: ["mentions", "actions"],
  vercel: ["deploy", "previewBuild"],
} as const;

function useClientName() {
  const { t } = useTranslation();
  const { client } = useGet(developerGuide$);
  return t(($) => {
    return $.onboarding.developer.clients[client];
  });
}

/** The prompt to paste, with a sample of what comes back. */
function PromptCard({
  prompt,
  answer,
}: {
  readonly prompt: string;
  readonly answer: string;
}) {
  const { t } = useTranslation();
  const { client: key } = useGet(developerGuide$);
  const client = useClientName();
  const copied = useGet(promptCopied$);
  const copy = useSet(markPromptCopied$);
  return (
    <>
      <section className={stepSurface({ className: "overflow-hidden" })}>
        <div className="grid gap-4 p-4 sm:p-6">
          <div className="flex items-center justify-between gap-3">
            <h2 className="text-sm font-medium">
              {t(
                ($) => {
                  return $.onboarding.developer.prompt.for;
                },
                { client },
              )}
            </h2>
            <CopyButton
              copyAction={async () => {
                await navigator.clipboard.writeText(prompt);
                copy();
                return true;
              }}
              showTooltip={false}
              onCopyFailed={() => {
                toast.error(
                  t(($) => {
                    return $.onboarding.developer.copyError;
                  }),
                );
              }}
              render={(props) => {
                return (
                  <Button
                    {...props}
                    size="sm"
                    variant="neutral"
                    className="group min-w-35 shrink-0"
                    aria-label={t(($) => {
                      return $.onboarding.developer.copyPrompt;
                    })}
                  >
                    {copied ? <Check aria-hidden /> : <Copy aria-hidden />}
                    {t(($) => {
                      return copied
                        ? $.chat.actions.copied
                        : $.onboarding.developer.copyPrompt;
                    })}
                  </Button>
                );
              }}
            />
          </div>
          <p className="min-h-21 text-base leading-7 text-pretty wrap-anywhere select-text">
            {prompt}
          </p>
        </div>
        <div className="flex gap-3 bg-muted p-4 sm:gap-4 sm:p-6">
          <span className="grid size-8 shrink-0 place-items-center">
            <ClientMark client={key} className="size-7" />
          </span>
          <div className="grid min-w-0 gap-1">
            <p className="text-xs leading-5 text-muted-foreground">
              {t(
                ($) => {
                  return $.onboarding.developer.prompt.reply;
                },
                { client },
              )}
            </p>
            <p className="min-h-12 text-base leading-6 text-pretty wrap-anywhere">
              {answer}
            </p>
          </div>
        </div>
      </section>
      <p
        role="status"
        className="mt-4 flex min-h-5 items-center justify-center gap-2 text-center text-sm text-muted-foreground"
      >
        {copied && (
          <>
            <Check size={16} aria-hidden className="shrink-0" />
            {t(
              ($) => {
                return $.onboarding.developer.prompt.paste;
              },
              { client },
            )}
          </>
        )}
      </p>
    </>
  );
}

function PromptStep({
  kind,
  name,
}: {
  readonly kind: keyof typeof taskExamples;
  readonly name: string;
}) {
  const { t } = useTranslation();
  const client = useClientName();
  const { session } = useGet(developerTarget$);
  const task = useGet(selectedTask$);
  const select = useSet(selectTask$);
  const copied = useGet(promptCopied$);
  const options: readonly (typeof taskExamples)[typeof kind][number][] =
    taskExamples[kind];
  const active =
    options.find((option) => {
      return option === task;
    }) ?? options[0]!;
  const values = {
    name,
    session: session?.name ?? "",
    folder: session?.folder ?? "",
    agent: session ? agentNames[session.agent] : "",
  };
  const group =
    kind === "session" || kind === "computer" ? kind : ("app" as const);
  return (
    <GuideLayout
      title={t(
        ($) => {
          return $.onboarding.developer.prompt[group];
        },
        { name: kind === "session" ? values.session : name, client },
      )}
      hint={t(
        ($) => {
          return group === "session"
            ? $.onboarding.developer.prompt.sessionHint
            : group === "computer"
              ? $.onboarding.developer.prompt.computerHint
              : $.onboarding.developer.prompt.appHint;
        },
        { client },
      )}
      illustration={<TaskScene />}
      primary={{
        label: t(($) => {
          return group === "session"
            ? $.onboarding.developer.prompt.openSession
            : group === "computer"
              ? $.onboarding.developer.computer.open
              : $.onboarding.developer.prompt.openOkou;
        }),
        disabled: !copied,
        finish: group === "app" ? "home" : "panel",
      }}
    >
      {kind !== "session" && (
        <Tabs value={active} onValueChange={select} className="mb-4 min-w-0">
          <TabsList
            className="h-auto w-full flex-wrap"
            aria-label={t(($) => {
              return $.onboarding.developer.prompt.choose;
            })}
          >
            {options.map((key) => {
              return (
                key !== "session" && (
                  <TabsTrigger
                    key={key}
                    value={key}
                    className="h-auto min-h-8 grow px-2 sm:px-3"
                  >
                    {t(($) => {
                      return $.onboarding.developer.labels[key];
                    })}
                  </TabsTrigger>
                )
              );
            })}
          </TabsList>
        </Tabs>
      )}
      <PromptCard
        prompt={t(($) => {
          return $.onboarding.developer.questions[active];
        }, values)}
        answer={t(($) => {
          return $.onboarding.developer.answers[active];
        }, values)}
      />
    </GuideLayout>
  );
}

export function DeveloperPromptStep() {
  const { computer, session } = useGet(developerTarget$);
  return (
    <PromptStep
      kind={session ? "session" : "computer"}
      name={computer?.name ?? ""}
    />
  );
}

function ConnectApp({
  app,
  name,
}: {
  readonly app: DeveloperApp;
  readonly name: string;
}) {
  const { t } = useTranslation();
  const choose = useSet(chooseDeveloperApp$);
  return (
    <Dialog
      open
      onOpenChange={(open) => {
        if (!open) {
          choose(null);
        }
      }}
    >
      <DialogContent maxWidth={480}>
        <DialogHeader>
          <DialogTitle>
            {t(
              ($) => {
                return $.onboarding.developer.app.connect;
              },
              { app: name },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.onboarding.developer.access[app];
            })}{" "}
            {t(
              ($) => {
                return $.onboarding.developer.app.review;
              },
              { app: name },
            )}
          </DialogDescription>
        </DialogHeader>
        <OnboardingConnectorSetup
          variant="inline"
          catalog$={developerConnectors$}
          connectorSlugs={[app]}
        />
      </DialogContent>
    </Dialog>
  );
}

export function DeveloperAppStep() {
  const { t } = useTranslation();
  const client = useClientName();
  const apps = useLastLoadable(developerConnectors$);
  const reload = useSet(reloadBuiltinConnectors$);
  const choose = useSet(chooseDeveloperApp$);
  const { app } = useGet(developerTarget$);
  const items = apps.state === "hasData" ? apps.data : [];
  const selected = items.find((item) => {
    return item.slug === app;
  });
  if (app && selected?.connected) {
    return <PromptStep kind={app} name={selected.label} />;
  }
  return (
    <GuideLayout
      title={t(($) => {
        return $.onboarding.developer.app.title;
      })}
      hint={t(
        ($) => {
          return $.onboarding.developer.app.hint;
        },
        { client },
      )}
      illustration={<TaskScene />}
    >
      {apps.state === "loading" ? (
        <GuideLoading />
      ) : items.length === 0 ? (
        <GuideCard>
          <p role="alert" className="text-sm text-muted-foreground">
            {t(($) => {
              return $.connectors.catalog.directory.builtinLoadFailed;
            })}
          </p>
          <Button
            variant="neutral"
            className="justify-self-start"
            onClick={reload}
          >
            {t(($) => {
              return $.remoteDevices.retry;
            })}
          </Button>
        </GuideCard>
      ) : (
        <div className="grid gap-3">
          {developerApps.map((slug) => {
            const item = items.find((candidate) => {
              return candidate.slug === slug;
            });
            return (
              item && (
                <GuideRow
                  key={slug}
                  icon={<ConnectorIcon icon={item.icon} size={28} />}
                  title={item.label}
                  hint={t(($) => {
                    return $.onboarding.developer.tasks[slug];
                  })}
                  status={
                    item.connected ? (
                      <ConnectorEntryStatus
                        tone="success"
                        className="text-xs text-muted-foreground"
                        label={t(($) => {
                          return $.connectors.card.connected;
                        })}
                      />
                    ) : undefined
                  }
                  action={
                    item.connected
                      ? undefined
                      : {
                          id: `guide-${slug}`,
                          label: t(($) => {
                            return $.connectors.actions.connect;
                          }),
                        }
                  }
                  onClick={() => {
                    choose(slug);
                  }}
                />
              )
            );
          })}
        </div>
      )}
      {app && selected && <ConnectApp app={app} name={selected.label} />}
    </GuideLayout>
  );
}
