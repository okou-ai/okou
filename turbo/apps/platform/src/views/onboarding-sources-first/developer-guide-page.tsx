import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import { surfaceVariants, RadioGroup, useMediaQuery } from "@okouai/ui";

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
} from "./developer-guide-parts.tsx";
import {
  emptyChatImg,
  emptyWorkflowImg,
  noConnectorImg,
} from "../okou-page/platform-assets.ts";
import {
  GuidePath,
  GuideScene,
  ClientTabs,
} from "./developer-guide-visual.tsx";
import { OnboardingPosterCard } from "./onboarding-step-parts.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import {
  DeveloperAppStep,
  DeveloperComputerStep,
} from "./developer-targets.tsx";

export function OnboardingRolePage() {
  const twoColumns = useMediaQuery("(width >= 64rem)");
  const { t } = useTranslation();
  const open = useSet(selectOnboardingRole$);
  const role = useGet(onboardingRole$);
  const pick = useSet(pickOnboardingRole$);
  const title = t(($) => {
    return $.onboarding.developer.roleTitle;
  });
  return (
    <OnboardingStepLayout
      guide={twoColumns}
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
        className="mx-auto grid w-full max-w-[640px] gap-y-3 sm:min-h-[300px] sm:grid-cols-2 sm:grid-rows-[1fr_auto] sm:gap-x-4 sm:gap-y-0"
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
  return (
    <ClientTabs
      client={client}
      panelClassName={surfaceVariants({
        className: "p-5 sm:p-6",
      })}
    >
      <CopyExample
        code
        title={
          client === "cursor"
            ? "mcp.json"
            : t(($) => {
                return $.webTerminal.title;
              })
        }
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
      <div className="mt-4 sm:mt-5">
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
          last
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
    </ClientTabs>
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
      guide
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
      primaryLabel={t(($) => {
        return $.onboarding.sourcesFirst.common.continue;
      })}
      onPrimary={next}
      primaryAction={connecting ? undefined : false}
      secondaryLabel={later}
      onSecondary={finish}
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
