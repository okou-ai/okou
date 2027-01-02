import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  RadioGroup,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
} from "@okouai/ui";
import {
  Blocks,
  BriefcaseBusiness,
  Check,
  ChevronRight,
  CodeXml,
  Cpu,
  Laptop,
  Layers2,
  MemoryStick,
  Monitor,
  Smartphone,
  UserRound,
} from "lucide-react";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detach, Reason } from "../../signals/utils.ts";
import {
  clientCommands,
  connectDeveloperPlan$,
  developerClients,
  developerGuide$,
  developerPlans$,
  navigateDeveloperGuide$,
  onboardingRole$,
  pickOnboardingRole$,
  selectDeveloperClient$,
  selectOnboardingRole$,
} from "../../signals/onboarding/developer-guide.ts";
import { OkouLogomark } from "../components/okou-logomark.tsx";
import { ProviderIcon } from "../okou-page/components/settings/provider-icons.tsx";
import { emptyChatImg } from "../okou-page/platform-assets.ts";
import { DeveloperComputerStep } from "./developer-computers.tsx";
import {
  GuideCard,
  GuideCommand,
  GuideLayout,
  GuideRow,
  guideInset,
} from "./developer-guide-parts.tsx";
import {
  ClientMark,
  GuidePath,
  GuideRoute,
  RolePreview,
  GuideScene,
  TaskScene,
} from "./developer-guide-visual.tsx";
import { DeveloperAppStep, DeveloperPromptStep } from "./developer-prompt.tsx";
import { DeveloperSessionStep } from "./developer-sessions.tsx";
import { OnboardingPosterCard, stepSurface } from "./onboarding-step-parts.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";

export function OnboardingRolePage() {
  const { t } = useTranslation();
  const open = useSet(selectOnboardingRole$);
  const role = useGet(onboardingRole$);
  const pick = useSet(pickOnboardingRole$);
  const title = t(($) => {
    return $.onboarding.developer.roleTitle;
  });
  return (
    <OnboardingStepLayout
      guide
      currentStep={1}
      totalSteps={6}
      title={title}
      description={t(($) => {
        return $.onboarding.developer.roleHint;
      })}
      illustration={<GuideScene src={emptyChatImg} />}
      primaryLabel={t(($) => {
        return $.onboarding.sourcesFirst.common.continue;
      })}
      primaryDisabled={!role}
      onPrimary={() => {
        if (role) {
          open(role);
        }
      }}
    >
      <RadioGroup
        aria-label={title}
        value={role ?? ""}
        onValueChange={(value) => {
          if (value === "developer" || value === "source_first") {
            pick(value);
          }
        }}
        className="mx-auto grid w-full max-w-[640px] gap-y-3 sm:min-h-[300px] sm:grid-cols-2 sm:grid-rows-[1fr_auto] sm:gap-x-4 sm:gap-y-0"
      >
        <OnboardingPosterCard
          className="border-border hover:bg-gray-50 dark:hover:bg-card-hover"
          value="source_first"
          selected={role === "source_first"}
          mark={<BriefcaseBusiness aria-hidden className="size-6" />}
          preview={<RolePreview kind="work" />}
          title={t(($) => {
            return $.onboarding.developer.work;
          })}
          description={t(($) => {
            return $.onboarding.developer.workHint;
          })}
        />
        <OnboardingPosterCard
          className="border-border hover:bg-gray-50 dark:hover:bg-card-hover"
          value="developer"
          selected={role === "developer"}
          mark={<CodeXml aria-hidden className="size-6" />}
          preview={<RolePreview kind="builder" />}
          title={t(($) => {
            return $.onboarding.developer.developer;
          })}
          description={t(($) => {
            return $.onboarding.developer.developerHint;
          })}
        />
      </RadioGroup>
    </OnboardingStepLayout>
  );
}

const plans = {
  "claude-code-oauth-token": "claude",
  "codex-oauth-token": "codex",
  antigravity: "gemini",
} as const;

function CloudSpecs() {
  const { t } = useTranslation();
  const specs = [
    {
      Icon: Cpu,
      label: t(($) => {
        return $.onboarding.developer.cloud.cpu;
      }),
    },
    {
      Icon: MemoryStick,
      label: t(($) => {
        return $.onboarding.developer.cloud.memory;
      }),
    },
    {
      Icon: Layers2,
      label: t(($) => {
        return $.onboarding.developer.cloud.sandboxes;
      }),
    },
  ];
  return (
    <ul className="mt-8 flex flex-wrap justify-between gap-x-4 gap-y-2 text-sm text-muted-foreground">
      {specs.map(({ Icon, label }) => {
        return (
          <li key={label} className="flex items-center gap-1.5">
            <Icon size={16} aria-hidden />
            {label}
          </li>
        );
      })}
    </ul>
  );
}

function CloudStep() {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const loaded = useLastLoadable(developerPlans$);
  const connect = useSet(connectDeveloperPlan$);
  const go = useSet(navigateDeveloperGuide$);
  const rows = loaded.state === "hasData" ? loaded.data : [];
  const next = () => {
    go({ stage: "goals" });
  };
  return (
    <GuideLayout
      title={t(($) => {
        return $.onboarding.developer.cloud.title;
      })}
      hint={t(($) => {
        return $.onboarding.developer.cloud.hint;
      })}
      illustration={<TaskScene />}
      supplement={<CloudSpecs />}
      primary={
        rows.some((row) => {
          return row.connected;
        })
          ? {
              label: t(($) => {
                return $.onboarding.developer.next;
              }),
              onClick: next,
            }
          : undefined
      }
    >
      <h2 className="text-lg leading-6 font-medium">
        {t(($) => {
          return $.onboarding.developer.cloud.plans;
        })}
      </h2>
      <p className="mt-1 mb-5 text-sm leading-5 text-muted-foreground">
        {t(($) => {
          return $.onboarding.developer.cloud.limits;
        })}
      </p>
      <div className="grid gap-3">
        {rows.map(({ type, connected }) => {
          const plan = plans[type];
          return (
            <GuideRow
              key={type}
              icon={<ProviderIcon type={type} size={28} />}
              title={t(($) => {
                return type === "antigravity"
                  ? $.onboarding.developer.cloud.geminiName
                  : type === "codex-oauth-token"
                    ? $.onboarding.developer.clients.codex
                    : $.onboarding.developer.clients.claude;
              })}
              hint={t(($) => {
                return $.onboarding.developer.cloud[plan];
              })}
              status={
                connected ? (
                  <span className="flex items-center gap-1.5 text-muted-foreground">
                    <Check
                      size={16}
                      aria-hidden
                      className="text-emerald-600 dark:text-emerald-400"
                    />
                    {t(($) => {
                      return $.onboarding.developer.cloud.signedIn;
                    })}
                  </span>
                ) : undefined
              }
              action={
                connected
                  ? undefined
                  : {
                      id: `guide-${type}`,
                      label: t(($) => {
                        return $.onboarding.developer.cloud.signIn;
                      }),
                    }
              }
              onClick={
                connected
                  ? undefined
                  : () => {
                      detach(connect(type, signal), Reason.DomCallback);
                    }
              }
            />
          );
        })}
      </div>
      <p className="my-4 text-center text-xs leading-5 text-muted-foreground">
        {t(($) => {
          return $.onboarding.developer.cloud.or;
        })}
      </p>
      <GuideRow
        icon={<OkouLogomark className="size-7 text-primary-300" />}
        title={t(($) => {
          return $.onboarding.developer.cloud.okou;
        })}
        hint={t(($) => {
          return $.onboarding.developer.cloud.credits;
        })}
        onClick={next}
      />
    </GuideLayout>
  );
}

function GoalStep() {
  const { t } = useTranslation();
  const go = useSet(navigateDeveloperGuide$);
  return (
    <GuideLayout
      title={t(($) => {
        return $.onboarding.developer.title;
      })}
      hint={t(($) => {
        return $.onboarding.developer.intro;
      })}
      illustration={<TaskScene />}
    >
      <div className="grid gap-3">
        <GuideRow
          icon={<Monitor size={22} />}
          title={t(($) => {
            return $.onboarding.developer.remote;
          })}
          hint={t(($) => {
            return $.onboarding.developer.remoteHint;
          })}
          onClick={() => {
            go({ goal: "remote", stage: "who" });
          }}
        />
        <GuideRow
          icon={<Smartphone size={22} />}
          title={t(($) => {
            return $.onboarding.developer.phone;
          })}
          hint={t(($) => {
            return $.onboarding.developer.phoneHint;
          })}
          onClick={() => {
            go({ goal: "phone", stage: "who" });
          }}
        />
        <GuideRow
          icon={<Blocks size={22} />}
          title={t(($) => {
            return $.onboarding.developer.apps;
          })}
          hint={t(($) => {
            return $.onboarding.developer.appsHint;
          })}
          onClick={() => {
            go({ goal: "apps", stage: "mcp" });
          }}
        />
      </div>
    </GuideLayout>
  );
}

function WhoStep() {
  const { t } = useTranslation();
  const phone = useGet(developerGuide$).goal === "phone";
  const go = useSet(navigateDeveloperGuide$);
  const computer = <Laptop className="size-7" />;
  const choices = [
    {
      self: true,
      label: t(($) => {
        return phone
          ? $.onboarding.developer.who.phoneSelf
          : $.onboarding.developer.who.remoteSelf;
      }),
      origin: phone ? (
        <Smartphone className="size-7" />
      ) : (
        <UserRound className="size-7" />
      ),
      via: undefined,
    },
    {
      self: false,
      label: t(($) => {
        return phone
          ? $.onboarding.developer.who.phoneAgent
          : $.onboarding.developer.who.remoteAgent;
      }),
      origin: <ClientMark client="codex" className="size-7" />,
      via: <OkouLogomark className="size-7 text-primary-300" />,
    },
  ];
  return (
    <GuideLayout
      title={t(($) => {
        return phone
          ? $.onboarding.developer.who.phone
          : $.onboarding.developer.who.remote;
      })}
      hint={t(($) => {
        return phone
          ? $.onboarding.developer.who.phoneHint
          : $.onboarding.developer.who.remoteHint;
      })}
      illustration={<TaskScene />}
    >
      <div className="grid gap-3 sm:grid-cols-2">
        {choices.map(({ self, label, origin, via }) => {
          return (
            <button
              key={label}
              type="button"
              onClick={() => {
                go({ stage: self ? "device" : "mcp", self });
              }}
              className={stepSurface({
                interactive: true,
                className:
                  "flex min-w-0 flex-col p-2 text-left focus-visible:ring-2 focus-visible:ring-ring",
              })}
            >
              <span className="flex h-28 w-full items-center rounded-surface-compact bg-muted px-4 dark:bg-nested-fill sm:h-40">
                <GuideRoute ends={[origin, computer]} via={via} />
              </span>
              <span className="flex w-full items-start gap-3 p-3 sm:p-4">
                <span className="min-w-0 flex-1 text-base leading-5 font-medium">
                  {label}
                </span>
                <ChevronRight
                  size={18}
                  aria-hidden
                  className="shrink-0 text-muted-foreground"
                />
              </span>
            </button>
          );
        })}
      </div>
    </GuideLayout>
  );
}

function ClientStep() {
  const { t } = useTranslation();
  const { client, goal } = useGet(developerGuide$);
  const select = useSet(selectDeveloperClient$);
  const go = useSet(navigateDeveloperGuide$);
  const question = t(($) => {
    return $.onboarding.developer.agentQuestion;
  });
  return (
    <GuideLayout
      title={t(($) => {
        return $.onboarding.developer.agentTitle;
      })}
      hint={t(
        ($) => {
          return $.onboarding.developer.agentHints[goal ?? "remote"];
        },
        {
          client: t(($) => {
            return $.onboarding.developer.clients[client];
          }),
        },
      )}
      illustration={
        <>
          <TaskScene />
          <GuidePath />
        </>
      }
      primary={{
        label: t(($) => {
          return $.onboarding.sourcesFirst.common.continue;
        }),
        onClick: () => {
          go({ stage: goal === "apps" ? "apps" : "device" });
        },
      }}
    >
      <GuideCard>
        <h2 className="text-lg leading-6 font-medium">{question}</h2>
        <Tabs
          value={client}
          onValueChange={(value) => {
            const next = developerClients.find((item) => {
              return item === value;
            });
            if (next) {
              select(next);
            }
          }}
          className="min-w-0"
        >
          <TabsList className="h-auto w-full flex-wrap" aria-label={question}>
            {developerClients.map((key) => {
              return (
                <TabsTrigger
                  key={key}
                  value={key}
                  className="h-auto min-h-8 grow px-1 sm:px-3"
                >
                  <ClientMark
                    client={key}
                    className="hidden size-4 sm:inline-flex"
                  />
                  {t(($) => {
                    return $.onboarding.developer.clients[key];
                  })}
                </TabsTrigger>
              );
            })}
          </TabsList>
          <TabsContent value={client} className="mt-5 grid min-w-0 gap-5">
            <div className={guideInset}>
              <p className="mb-2 font-medium">
                {client === "cursor"
                  ? "mcp.json"
                  : t(($) => {
                      return client === "t3"
                        ? $.onboarding.developer.serverUrl
                        : $.webTerminal.title;
                    })}
              </p>
              <GuideCommand
                text={clientCommands[client]}
                label={t(($) => {
                  return client === "cursor"
                    ? $.onboarding.developer.cursorLabel
                    : client === "t3"
                      ? $.onboarding.developer.copyUrl
                      : $.remoteDevices.copyCommand;
                })}
              />
            </div>
            <p className="min-h-15 text-sm leading-5 text-pretty text-muted-foreground sm:min-h-10">
              {t(($) => {
                return $.onboarding.developer.instructions[client];
              })}
            </p>
          </TabsContent>
        </Tabs>
      </GuideCard>
    </GuideLayout>
  );
}

export function DeveloperGuidePage() {
  const { stage } = useGet(developerGuide$);
  switch (stage) {
    case "cloud": {
      return <CloudStep />;
    }
    case "goals": {
      return <GoalStep />;
    }
    case "who": {
      return <WhoStep />;
    }
    case "mcp": {
      return <ClientStep />;
    }
    case "device": {
      return <DeveloperComputerStep />;
    }
    case "sessions": {
      return <DeveloperSessionStep />;
    }
    case "prompt": {
      return <DeveloperPromptStep />;
    }
    case "apps": {
      return <DeveloperAppStep />;
    }
  }
}
