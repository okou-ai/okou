import { useGet, useSet } from "ccstate-react";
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
  surfaceVariants,
} from "@okouai/ui";
import { Laptop, Play } from "lucide-react";
import {
  chooseDeveloperTarget$,
  developerGuide$,
  showingTaskPreview$,
  showTaskPreview$,
} from "../../signals/onboarding/developer-guide.ts";
import { channelIosAppIllustrationImg } from "../okou-page/platform-assets.ts";
import { ClientMark, GuidePath } from "./developer-guide-visual.tsx";
import { ConnectorEntryStatus } from "../okou-page/components/settings/connector-entry-card.tsx";
import { SwitchDevice } from "./developer-guide-parts.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";

/** A sample never enters the device directory or receives a device ID. */
export function PairingDemo({
  platform,
}: {
  readonly platform: "mac" | "linux";
}) {
  const { t } = useTranslation();
  const phone = useGet(developerGuide$).goal === "phone";
  const choose = useSet(chooseDeveloperTarget$);
  const name =
    platform === "linux"
      ? "Build server"
      : phone
        ? "MacBook Pro"
        : "Studio Mac";
  return (
    <Dialog>
      <DialogTrigger
        render={
          <Button
            variant="neutral"
            className="mt-4 h-auto min-h-9 w-full py-1.5 whitespace-normal"
          />
        }
      >
        <Play aria-hidden />
        {t(($) => {
          return $.onboarding.developer.simulatePairing;
        })}
      </DialogTrigger>
      <DialogContent
        maxWidth={480}
        closeLabel={t(($) => {
          return $.connectors.actions.close;
        })}
      >
        <DialogHeader>
          <DialogTitle>
            {t(
              ($) => {
                return $.onboarding.developer.pairTitle;
              },
              { name },
            )}
          </DialogTitle>
          <DialogDescription>
            {t(($) => {
              return $.onboarding.developer.pairHint;
            })}
          </DialogDescription>
        </DialogHeader>
        <div className="flex items-center gap-3 rounded-xl bg-nested-fill p-4">
          <Laptop aria-hidden size={22} />
          <div>
            <p className="font-medium">{name}</p>
            <p className="text-sm text-muted-foreground">
              {t(($) => {
                return platform === "mac"
                  ? $.onboarding.developer.pairMac
                  : $.onboarding.developer.pairLinux;
              })}
            </p>
          </div>
        </div>
        <DialogFooter>
          <DialogClose render={<Button variant="neutral" />}>
            {t(($) => {
              return $.remoteDevices.cancel;
            })}
          </DialogClose>
          <DialogClose
            render={<Button />}
            onClick={() => {
              choose({ kind: "demo", name });
            }}
          >
            {t(($) => {
              return $.onboarding.developer.linkComputer;
            })}
          </DialogClose>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

export function PhoneDemo({ name }: { readonly name: string }) {
  const { t } = useTranslation();
  const preview = useGet(showingTaskPreview$);
  const show = useSet(showTaskPreview$);
  const choose = useSet(chooseDeveloperTarget$);
  return (
    <OnboardingStepLayout
      guide
      currentStep={preview ? 3 : 2}
      totalSteps={3}
      illustration={<GuidePath scene={channelIosAppIllustrationImg} />}
      title={t(($) => {
        return preview
          ? $.localAgent.home.title
          : $.onboarding.developer.switchPhone;
      })}
      description={t(($) => {
        return $.onboarding.developer.exampleHint;
      })}
      primaryLabel={t(($) => {
        return preview
          ? $.onboarding.developer.endDemo
          : $.onboarding.developer.previewPhone;
      })}
      onPrimary={() => {
        if (preview) {
          choose(null);
        } else {
          show(true);
        }
      }}
      onBack={() => {
        if (preview) {
          show(false);
        } else {
          choose(null);
        }
      }}
    >
      <div
        className={surfaceVariants({
          className:
            "mx-auto grid w-full max-w-[640px] grid-cols-1 gap-4 p-5 sm:gap-5 sm:p-6",
        })}
      >
        <div className="flex flex-wrap items-center gap-3">
          <Laptop aria-hidden size={22} />
          <h2 className="min-w-0 flex-1 text-lg font-medium wrap-anywhere">
            {name}
          </h2>
          <SwitchDevice />
        </div>
        {preview ? (
          <div className="divide-y divide-divider border-t border-divider">
            {(["claude", "codex"] as const).map((client) => {
              return (
                <div
                  key={client}
                  className="flex flex-wrap items-center gap-3 py-4 last:pb-0"
                >
                  <ClientMark client={client} className="size-6" />
                  <span className="flex-1 font-medium">
                    {t(($) => {
                      return $.onboarding.developer.clients[client];
                    })}
                  </span>
                  <ConnectorEntryStatus
                    tone={client === "claude" ? "warning" : "success"}
                    className="text-sm text-muted-foreground"
                    label={t(($) => {
                      return client === "claude"
                        ? $.localAgent.blocked
                        : $.localAgent.working;
                    })}
                  />
                </div>
              );
            })}
          </div>
        ) : (
          <p className="text-sm leading-6 text-muted-foreground">
            {t(($) => {
              return $.onboarding.developer.phoneHint;
            })}
          </p>
        )}
      </div>
    </OnboardingStepLayout>
  );
}
