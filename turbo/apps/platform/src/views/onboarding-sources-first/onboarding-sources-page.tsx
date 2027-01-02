import { useGet, useLastLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  Dialog,
  DialogClose,
  DialogContent,
  DialogDescription,
  DialogFooter,
  DialogHeader,
  DialogTitle,
  DialogTrigger,
} from "@okouai/ui";
import type { ConnectorSlug } from "@okouai/api-contracts/contracts/connector-identity";
import type { OnboardingIndustry } from "@okouai/core/onboarding-industry";
import { captureSourceOnboardingConnectStarted$ } from "../../signals/bootstrap/source-onboarding-telemetry.ts";
import type { PlatformConnectorCatalogConnectItem } from "../../signals/connector-domain.ts";
import { onboardingSourceConnectors$ } from "../../signals/onboarding/onboarding-sources-first-catalog.ts";
import { advanceWithRecommendations$ } from "../../signals/onboarding/onboarding-recommendation.ts";
import { rootSignal$ } from "../../signals/root-signal.ts";
import { OnboardingConnectorSetup } from "../onboarding/onboarding-connectors.tsx";
import { publicSiteUrl } from "../../lib/public-site-url.ts";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import {
  FEATURED_SOURCE_SLUGS,
  INDUSTRY_SOURCE_SLUGS,
} from "./onboarding-sources-first-data.ts";
import { useSourcesFirstFlow } from "./use-sources-first-flow.ts";
import { OnboardingSecurityLink } from "./onboarding-industry-parts.tsx";
import { OnboardingSourceOutcome } from "./onboarding-source-outcome.tsx";
import { OnboardingWorkTools } from "./onboarding-work-tools.tsx";
import { useMobileOnboarding } from "../onboarding/use-mobile-onboarding.ts";
import { ProductIllustration } from "../components/product-illustration.tsx";

/** The field answered on the step before decides which sources appear. */
function featuredSlugsFor(
  industry: OnboardingIndustry | null,
): readonly ConnectorSlug[] {
  return industry === null
    ? FEATURED_SOURCE_SLUGS
    : INDUSTRY_SOURCE_SLUGS[industry];
}

const WORK_TOOL_COUNT = 6;

/**
 * Work changes the industry in place. A connected tool from another industry
 * takes the place of a suggestion, so the grid keeps its height.
 */
function workToolSlugs(
  featured: readonly ConnectorSlug[],
  connectedElsewhere: readonly ConnectorSlug[],
): readonly ConnectorSlug[] {
  const suggested = Math.max(
    WORK_TOOL_COUNT / 2,
    WORK_TOOL_COUNT - connectedElsewhere.length,
  );
  return [...connectedElsewhere, ...featured.slice(0, suggested)];
}

function isOnboardingSourceSlug(slug: string): boolean {
  return FEATURED_SOURCE_SLUGS.some((featuredSlug) => {
    return featuredSlug === slug;
  });
}

function connectedOnboardingSlugs(
  connectors: readonly PlatformConnectorCatalogConnectItem[],
): readonly ConnectorSlug[] {
  return connectors.flatMap((connector) => {
    return isOnboardingSourceSlug(connector.slug) && connector.connected
      ? [connector.slug]
      : [];
  });
}

function SourcesSkipDialogContent({ onSkip }: { readonly onSkip: () => void }) {
  const { t } = useTranslation();
  return (
    <DialogContent
      maxWidth={560}
      contentClassName="gap-8 px-6 py-10 sm:p-10"
      closeLabel={t(($) => {
        return $.connectors.actions.close;
      })}
    >
      <ProductIllustration
        name="onboarding-skip-sources"
        className="mx-auto h-44 w-auto max-w-full object-contain sm:h-52"
      />
      <DialogHeader className="gap-4 sm:text-center">
        <DialogTitle className="text-xl leading-7">
          {t(($) => {
            return $.onboarding.sourcesFirst.sources.skipDialog.title;
          })}
        </DialogTitle>
        <DialogDescription className="leading-6">
          {t(($) => {
            return $.onboarding.sourcesFirst.sources.skipDialog.description;
          })}
        </DialogDescription>
      </DialogHeader>
      <DialogFooter className="mx-auto w-full max-w-xs flex-col gap-3 sm:flex-col">
        <DialogClose render={<Button type="button" size="lg" />}>
          {t(($) => {
            return $.onboarding.sourcesFirst.sources.skipDialog.connect;
          })}
        </DialogClose>
        <DialogClose
          render={<Button type="button" size="lg" variant="quiet" />}
          onClick={onSkip}
        >
          {t(($) => {
            return $.onboarding.sourcesFirst.sources.skipDialog.skip;
          })}
        </DialogClose>
      </DialogFooter>
    </DialogContent>
  );
}

function useSourceExplanation(
  industry: OnboardingIndustry | null,
  connectors: readonly PlatformConnectorCatalogConnectItem[],
  work: boolean,
) {
  const mobile = useMobileOnboarding();
  const { t } = useTranslation();
  const outcomeIndustry = industry ?? "other";
  const outcomeConnector = connectors.find((connector) => {
    return connector.slug === INDUSTRY_SOURCE_SLUGS[outcomeIndustry][0];
  });
  const showOutcome = outcomeConnector !== undefined;
  const title = t(($) => {
    return showOutcome || work
      ? $.onboarding.sourcesFirst.outcomes.title
      : $.onboarding.sourcesFirst.sources.title;
  });
  return {
    title: work ? <span className="block text-balance">{title}</span> : title,
    description: t(($) => {
      return work
        ? $.onboarding.sourcesFirst.work.copy
        : $.onboarding.sourcesFirst.sources.copy;
    }),
    mobileTitle: work
      ? t(($) => {
          return $.onboarding.sourcesFirst.work.question;
        })
      : undefined,
    mobileDescription: t(($) => {
      return work
        ? $.onboarding.sourcesFirst.work.mobileCopy
        : $.onboarding.sourcesFirst.mobile.sourcesCopy;
    }),
    // On a phone it would come between the question and its answers.
    illustration: showOutcome && !(work && mobile) && (
      <OnboardingSourceOutcome
        industry={outcomeIndustry}
        connector={outcomeConnector}
      />
    ),
  };
}

export function OnboardingSourcesPage() {
  const { t, i18n } = useTranslation();
  const captureConnectStarted = useSet(captureSourceOnboardingConnectStarted$);
  const flow = useSourcesFirstFlow("sources");
  const rootSignal = useGet(rootSignal$);
  const advance = useSet(advanceWithRecommendations$);
  const catalogLoadable = useLastLoadable(onboardingSourceConnectors$);
  const explanation = useSourceExplanation(
    flow.draft.industry,
    catalogLoadable.state === "hasData" ? catalogLoadable.data : [],
    flow.roleFirst,
  );
  const unanswered = flow.roleFirst && flow.draft.industry === null;
  const connectedSlugs =
    catalogLoadable.state === "hasData"
      ? connectedOnboardingSlugs(catalogLoadable.data)
      : [];
  // Keep previously connected sources visible even when they are not featured
  // for the selected field, so Continue reflects a source shown on this step.
  const featuredSlugs = featuredSlugsFor(flow.draft.industry);
  const extraConnectedSlugs = connectedSlugs.filter((slug) => {
    return !featuredSlugs.some((featured) => {
      return featured === slug;
    });
  });

  return (
    <Dialog>
      <OnboardingStepLayout
        currentStep={flow.currentStep}
        totalSteps={flow.totalSteps}
        {...explanation}
        mobileFooter={
          <details className="text-sm text-muted-foreground">
            <summary className="cursor-default rounded-lg py-3 hover:text-foreground">
              {t(($) => {
                return $.onboarding.sourcesFirst.mobile.permissionsLabel;
              })}
            </summary>
            <p className="mt-1 leading-6">
              {t(($) => {
                return $.onboarding.sourcesFirst.sources.permissions;
              })}
            </p>
            <OnboardingSecurityLink />
          </details>
        }
        trustPoints={[
          t(($) => {
            return $.onboarding.sourcesFirst.sources.permissions;
          }),
        ]}
        footnote={
          <a
            className="text-brand-text hover:text-brand-text-hover"
            href={publicSiteUrl(
              i18n.resolvedLanguage ?? i18n.language,
              "security",
            )}
            target="_blank"
            rel="noopener noreferrer"
          >
            {t(($) => {
              return $.onboarding.sourcesFirst.sources.securityLink;
            })}
          </a>
        }
        primaryLabel={t(($) => {
          return $.onboarding.sourcesFirst.common.continue;
        })}
        onPrimary={() => {
          advance(
            i18n.resolvedLanguage || i18n.language || "en-US",
            rootSignal,
          );
        }}
        primaryDisabled={unanswered || connectedSlugs.length === 0}
        secondaryAction={
          <DialogTrigger
            render={
              <Button
                type="button"
                size="lg"
                variant="quiet"
                disabled={unanswered}
                className="max-sm:px-3"
              />
            }
          >
            {t(($) => {
              return $.onboarding.common.skip;
            })}
          </DialogTrigger>
        }
        onBack={flow.goBack}
      >
        {flow.roleFirst ? (
          <OnboardingWorkTools industry={flow.draft.industry}>
            <OnboardingConnectorSetup
              connectorSlugs={workToolSlugs(featuredSlugs, extraConnectedSlugs)}
              variant="sources"
              rows
              onConnectStart={captureConnectStarted}
              captureSourceConnections
            />
          </OnboardingWorkTools>
        ) : (
          <OnboardingConnectorSetup
            connectorSlugs={[...featuredSlugs, ...extraConnectedSlugs]}
            variant="sources"
            onConnectStart={captureConnectStarted}
            captureSourceConnections
          />
        )}
      </OnboardingStepLayout>
      <SourcesSkipDialogContent onSkip={flow.goSkip} />
    </Dialog>
  );
}
