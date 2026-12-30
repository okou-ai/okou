import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  surfaceVariants,
  RadioGroup,
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
} from "@okouai/ui";

import {
  Blocks,
  BriefcaseBusiness,
  CodeXml,
  Monitor,
  Smartphone,
} from "lucide-react";
import {
  clientCommands,
  developerGuide$,
  selectDeveloperClient$,
  selectOnboardingRole$,
  onboardingRole$,
  pickOnboardingRole$,
  finishDeveloperGuide$,
  navigateDeveloperGuide$,
  type DeveloperClient,
} from "../../signals/onboarding/developer-guide.ts";
import {
  GuideRow,
  GuideDisclosure,
  CopyExample,
  SetUpLater,
} from "./developer-guide-parts.tsx";
import {
  emptyChatImg,
  emptyWorkflowImg,
  noConnectorImg,
} from "../okou-page/platform-assets.ts";
import {
  GuidePath,
  GuideScene,
  ClientMark,
} from "./developer-guide-visual.tsx";
import { OnboardingPosterCard } from "./onboarding-step-parts.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import {
  DeveloperAppStep,
  DeveloperComputerStep,
} from "./developer-targets.tsx";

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
      currentStep={1}
      totalSteps={3}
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
        className="mx-auto grid w-full max-w-2xl gap-y-3 sm:min-h-[300px] sm:grid-cols-2 sm:grid-rows-[1fr_auto] sm:gap-x-4 sm:gap-y-0"
      >
        <OnboardingPosterCard
          value="source_first"
          selected={role === "source_first"}
          mark={<BriefcaseBusiness aria-hidden className="size-6 sm:size-11" />}
          title={t(($) => {
            return $.onboarding.developer.work;
          })}
          description={t(($) => {
            return $.onboarding.developer.workHint;
          })}
        />
        <OnboardingPosterCard
          value="developer"
          selected={role === "developer"}
          mark={<CodeXml aria-hidden className="size-6 sm:size-11" />}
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

function ClientStep({ client }: { readonly client: DeveloperClient }) {
  const { t } = useTranslation();
  const select = useSet(selectDeveloperClient$);
  return (
    <Tabs
      className={surfaceVariants({
        className: "@container min-w-0 px-5 pt-5 pb-2 sm:px-7 sm:pt-7 sm:pb-3",
      })}
      value={client}
      onValueChange={(value) => {
        if (value === "codex" || value === "claude" || value === "cursor") {
          select(value);
        }
      }}
    >
      <TabsList
        className="h-auto w-full flex-wrap"
        aria-label={t(($) => {
          return $.onboarding.developer.agentTitle;
        })}
      >
        {(["codex", "claude", "cursor"] as const).map((key) => {
          return (
            <TabsTrigger
              key={key}
              value={key}
              className="h-auto min-h-8 grow px-1 @[260px]:px-2 sm:px-3"
            >
              <ClientMark
                client={key}
                className="hidden size-4 @[304px]:inline-flex"
              />
              {t(($) => {
                return $.onboarding.developer.clients[key];
              })}
            </TabsTrigger>
          );
        })}
      </TabsList>
      <TabsContent value={client} className="mt-4 min-w-0 sm:mt-6">
        <CopyExample
          code
          hint={t(($) => {
            return $.onboarding.developer.instructions[client];
          })}
          label={t(($) => {
            return client === "cursor"
              ? $.onboarding.developer.cursorLabel
              : $.remoteDevices.copyCommand;
          })}
          text={clientCommands[client]}
        />
        <div className="mt-5 sm:mt-6">
          <GuideDisclosure
            title={t(($) => {
              return $.onboarding.developer.subscriptionQuestion;
            })}
          >
            {t(($) => {
              return $.onboarding.developer.subscriptionAnswer;
            })}
          </GuideDisclosure>
          <GuideDisclosure
            title={t(($) => {
              return $.onboarding.developer.check;
            })}
          >
            {t(
              ($) => {
                return $.onboarding.developer.checkHint;
              },
              {
                client: t(($) => {
                  return $.onboarding.developer.clients[client];
                }),
              },
            )}
          </GuideDisclosure>
        </div>
      </TabsContent>
    </Tabs>
  );
}

export function DeveloperGuidePage() {
  const { t } = useTranslation();
  const { step, goal, client } = useGet(developerGuide$);
  const go = useSet(navigateDeveloperGuide$);
  const open = useSet(selectOnboardingRole$);
  const finish = useSet(finishDeveloperGuide$);
  if (step === "apps") {
    return <DeveloperAppStep />;
  }
  if (step === "computer") {
    return <DeveloperComputerStep />;
  }
  const connecting = step === "client";
  const later = t(($) => {
    return $.onboarding.developer.later;
  });
  const fees = t(($) => {
    return $.onboarding.developer.fees;
  });
  const next = () => {
    return go(goal, true);
  };
  return (
    <OnboardingStepLayout
      currentStep={1}
      totalSteps={4}
      showProgress={connecting}
      illustration={
        connecting ? (
          <GuidePath scene={noConnectorImg} />
        ) : (
          <GuideScene src={emptyWorkflowImg} />
        )
      }
      footnote={connecting ? undefined : fees}
      mobileFooter={
        connecting ? undefined : (
          <p className="text-sm text-muted-foreground">{fees}</p>
        )
      }
      title={t(($) => {
        return connecting
          ? $.onboarding.developer.agentTitle
          : $.onboarding.developer.title;
      })}
      description={t(($) => {
        return connecting
          ? $.onboarding.developer.agentHint
          : $.onboarding.developer.intro;
      })}
      onBack={
        connecting
          ? () => {
              return go(null);
            }
          : () => {
              return open("choose");
            }
      }
      primaryLabel={
        connecting
          ? t(($) => {
              return $.onboarding.sourcesFirst.common.continue;
            })
          : later
      }
      onPrimary={connecting ? next : finish}
      secondaryLabel={connecting ? later : undefined}
      onSecondary={connecting ? finish : undefined}
      primaryAction={connecting ? undefined : <SetUpLater />}
    >
      <div className="mx-auto grid w-full max-w-[640px] gap-3 sm:gap-4">
        {connecting ? (
          <ClientStep client={client} />
        ) : (
          <>
            <GuideRow
              icon={<Monitor size={22} />}
              title={t(($) => {
                return $.onboarding.developer.remote;
              })}
              hint={t(($) => {
                return $.onboarding.developer.remoteHint;
              })}
              onClick={() => {
                return go("remote");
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
                return go("phone");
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
                return go("apps");
              }}
            />
          </>
        )}
      </div>
    </OnboardingStepLayout>
  );
}
