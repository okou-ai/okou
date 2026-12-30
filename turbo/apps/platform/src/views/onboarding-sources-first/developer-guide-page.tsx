import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { Tabs, TabsList, TabsTrigger, TabsContent } from "@okouai/ui";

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
  finishDeveloperGuide$,
  navigateDeveloperGuide$,
  type DeveloperClient,
} from "../../signals/onboarding/developer-guide.ts";
import { GuideRow, CopyExample, SetUpLater } from "./developer-guide-parts.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import {
  DeveloperAppStep,
  DeveloperComputerStep,
} from "./developer-targets.tsx";

export function OnboardingRolePage() {
  const { t } = useTranslation();
  const open = useSet(selectOnboardingRole$);
  return (
    <OnboardingStepLayout
      currentStep={1}
      totalSteps={1}
      showProgress={false}
      title={t(($) => {
        return $.onboarding.developer.roleTitle;
      })}
      description={t(($) => {
        return $.onboarding.developer.roleHint;
      })}
      primaryLabel={t(($) => {
        return $.onboarding.sourcesFirst.common.continue;
      })}
      onPrimary={() => {
        return open("source_first");
      }}
      primaryAction={false}
    >
      <div className="mx-auto grid w-full max-w-[560px] gap-3">
        <GuideRow
          icon={<BriefcaseBusiness size={22} />}
          title={t(($) => {
            return $.onboarding.developer.work;
          })}
          hint={t(($) => {
            return $.onboarding.developer.workHint;
          })}
          onClick={() => {
            return open("source_first");
          }}
        />
        <GuideRow
          icon={<CodeXml size={22} />}
          title={t(($) => {
            return $.onboarding.developer.developer;
          })}
          hint={t(($) => {
            return $.onboarding.developer.developerHint;
          })}
          onClick={() => {
            return open("developer");
          }}
        />
      </div>
    </OnboardingStepLayout>
  );
}

function ClientStep({ client }: { readonly client: DeveloperClient }) {
  const { t } = useTranslation();
  const select = useSet(selectDeveloperClient$);
  return (
    <Tabs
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
            <TabsTrigger key={key} value={key} className="h-auto min-h-8 grow">
              {t(($) => {
                return $.onboarding.developer.clients[key];
              })}
            </TabsTrigger>
          );
        })}
      </TabsList>
      <TabsContent value={client} className="mt-4 grid gap-3">
        <CopyExample
          code
          label={t(($) => {
            return client === "cursor"
              ? $.onboarding.developer.cursorLabel
              : $.remoteDevices.copyCommand;
          })}
          text={clientCommands[client]}
        />
        <p className="text-sm leading-6 text-muted-foreground">
          {t(($) => {
            return $.onboarding.developer.instructions[client];
          })}
        </p>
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
      totalSteps={3}
      showProgress={connecting}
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
      <div className="mx-auto grid w-full max-w-[560px] gap-3">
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
