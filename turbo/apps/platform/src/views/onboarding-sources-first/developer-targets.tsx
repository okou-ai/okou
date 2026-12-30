import type { ReactNode } from "react";
import { useGet, useSet, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detachedNavigateTo$ } from "../../signals/route.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { finishPhoneOnboarding$ } from "../../signals/onboarding/onboarding-actions.ts";
import { useTranslation } from "react-i18next";
import { Button, surfaceVariants } from "@okouai/ui";
import { Laptop, RefreshCw } from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import type { RemoteDeviceConnection } from "@okouai/api-contracts/contracts/remote-devices";
import { ROUTES } from "../../signals/route-paths.ts";
import { invalidateRemoteDeviceDirectory$ } from "../../signals/remote-device-directory.ts";
import { reloadBuiltinConnectors$ } from "../../signals/external/connectors.ts";
import {
  chooseDeveloperTarget$,
  developerApps,
  developerComputers$,
  developerConnectors$,
  developerGuide$,
  developerTarget$,
  finishDeveloperGuide$,
  navigateDeveloperGuide$,
} from "../../signals/onboarding/developer-guide.ts";
import { OnboardingConnectorSetup } from "../onboarding/onboarding-connectors.tsx";
import { ComputerInstallOptions } from "../okou-page/computer-use-download-dialog.tsx";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { ConnectorEntryStatus } from "../okou-page/components/settings/connector-entry-card.tsx";
import { useDeviceHost } from "../okou-page/remote-device-directory.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import { GuideRow, CopyExample, SetUpLater } from "./developer-guide-parts.tsx";

function TargetLayout({
  title,
  hint,
  ready,
  children,
}: {
  readonly title: string;
  readonly hint: string;
  readonly ready: boolean;
  readonly children: ReactNode;
}) {
  const { t } = useTranslation();
  const { goal } = useGet(developerGuide$);
  const target = useGet(developerTarget$);
  const choose = useSet(chooseDeveloperTarget$);
  const go = useSet(navigateDeveloperGuide$);
  const finish = useSet(finishDeveloperGuide$);
  const total = goal === "phone" ? 2 : 3;
  return (
    <OnboardingStepLayout
      currentStep={ready ? total : total - 1}
      totalSteps={total}
      title={title}
      description={hint}
      onBack={() => {
        if (target) {
          choose(null);
        } else {
          go(goal === "phone" ? null : goal);
        }
      }}
      primaryLabel={t(($) => {
        return ready
          ? $.onboarding.developer.finish
          : $.onboarding.developer.later;
      })}
      onPrimary={finish}
      primaryAction={ready ? undefined : <SetUpLater />}
    >
      <div className="mx-auto grid w-full max-w-[560px] gap-3">{children}</div>
    </OnboardingStepLayout>
  );
}

function Refresh({
  busy,
  refresh,
}: {
  readonly busy: boolean;
  readonly refresh: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Button
      className="justify-self-start"
      size="sm"
      variant="quiet"
      onClick={refresh}
      pending={busy}
      disabled={busy}
    >
      <RefreshCw aria-hidden />
      {t(($) => {
        return $.onboarding.developer.refresh;
      })}
    </Button>
  );
}

function ComputerRow({
  id,
  name,
  connection,
  phone,
}: {
  readonly id: string;
  readonly name: string;
  readonly connection: RemoteDeviceConnection;
  readonly phone: boolean;
}) {
  const { t } = useTranslation();
  const host = useDeviceHost(connection);
  const choose = useSet(chooseDeveloperTarget$);
  const offline = host?.status === "offline";
  const unsupported =
    phone && !(connection.supportsAgent && connection.supportsTerminal);
  const online = host?.status === "online";
  return (
    <GuideRow
      icon={<Laptop size={22} />}
      title={name}
      hint={
        unsupported ? (
          t(($) => {
            return $.onboarding.developer.update;
          })
        ) : offline ? (
          t(($) => {
            return $.onboarding.developer.offline;
          })
        ) : (
          <ConnectorEntryStatus
            tone={online ? "success" : "neutral"}
            label={t(($) => {
              return online
                ? $.remoteDevices.online
                : $.onboarding.developer.unknown;
            })}
          />
        )
      }
      onClick={
        unsupported || !online
          ? undefined
          : () => {
              return choose({ kind: "computer", id });
            }
      }
    />
  );
}

function PhoneHandoff({ name }: { readonly name: string }) {
  const { t } = useTranslation();
  const signal = useGet(pageSignal$);
  const choose = useSet(chooseDeveloperTarget$);
  const navigate = useSet(detachedNavigateTo$);
  const [completion, complete] = useLoadableSet(finishPhoneOnboarding$);
  const busy = completion.state === "loading";
  const ready = completion.state === "hasData";
  const url = new URL(ROUTES.computers, window.location.origin).href;
  return (
    <OnboardingStepLayout
      currentStep={2}
      totalSteps={2}
      title={t(($) => {
        return $.onboarding.developer.switchPhone;
      })}
      description={t(
        ($) => {
          return $.onboarding.developer.phoneSteps;
        },
        { name },
      )}
      primaryLabel={t(($) => {
        return ready
          ? $.onboarding.sourcesFirst.common.continue
          : $.onboarding.developer.finishPhone;
      })}
      primaryBusy={busy}
      primaryDisabled={busy}
      onBack={
        ready || busy
          ? undefined
          : () => {
              choose(null);
            }
      }
      onPrimary={() => {
        if (ready) {
          navigate(ROUTES.home, { replace: true });
        } else {
          detach(complete(signal), Reason.DomCallback);
        }
      }}
    >
      <div
        className={surfaceVariants({
          className:
            "mx-auto grid w-full max-w-[480px] justify-items-center gap-4 p-5 text-center",
        })}
      >
        {ready ? (
          <>
            <QRCodeSVG
              value={url}
              size={176}
              marginSize={4}
              title={t(($) => {
                return $.remoteDevices.title;
              })}
            />
            <a
              href={url}
              className="text-sm font-medium wrap-anywhere underline"
            >
              {url}
            </a>
          </>
        ) : (
          <>
            <Laptop aria-hidden size={32} />
            <p className="max-w-full text-base font-medium wrap-anywhere">
              {name}
            </p>
          </>
        )}
        <p className="text-sm text-muted-foreground">
          {t(($) => {
            return $.onboarding.developer.phoneAccess;
          })}
        </p>
        {completion.state === "hasError" && (
          <p role="alert">
            {t(($) => {
              return $.shared.errorBoundary.title;
            })}
          </p>
        )}
      </div>
    </OnboardingStepLayout>
  );
}

function ClientPrompt({ text }: { readonly text: string }) {
  const { t } = useTranslation();
  const { client: key } = useGet(developerGuide$);
  const client = t(($) => {
    return $.onboarding.developer.clients[key];
  });
  return (
    <TargetLayout
      ready
      title={t(
        ($) => {
          return $.onboarding.developer.back;
        },
        { client },
      )}
      hint={t(
        ($) => {
          return $.onboarding.developer.send;
        },
        { client },
      )}
    >
      <CopyExample
        text={text}
        label={t(($) => {
          return $.onboarding.developer.copyPrompt;
        })}
      />
      <p className="text-sm leading-6 text-muted-foreground">
        {t(($) => {
          return $.onboarding.developer.permission;
        })}
      </p>
    </TargetLayout>
  );
}

export function DeveloperComputerStep() {
  const { t } = useTranslation();
  const { goal } = useGet(developerGuide$);
  const target = useGet(developerTarget$);
  const computers = useLastLoadable(developerComputers$);
  const refresh = useSet(invalidateRemoteDeviceDirectory$);
  const go = useSet(navigateDeveloperGuide$);
  const phone = goal === "phone";
  const rows = computers.state === "hasData" ? computers.data : [];
  const selected = rows.find((row) => {
    return target?.kind === "computer" && row.id === target.id;
  });
  if (selected) {
    return phone ? (
      <PhoneHandoff name={selected.name} />
    ) : (
      <ClientPrompt
        text={t(
          ($) => {
            return $.onboarding.developer.remotePrompt;
          },
          {
            name: selected.name,
          },
        )}
      />
    );
  }
  return (
    <TargetLayout
      ready={false}
      title={t(($) => {
        return phone
          ? $.onboarding.sourcesFirst.computer.title
          : $.onboarding.developer.otherComputer;
      })}
      hint={t(($) => {
        return phone
          ? $.onboarding.developer.ownSetup
          : $.onboarding.developer.otherSetup;
      })}
    >
      {computers.state === "hasError" && (
        <p role="alert">
          {t(($) => {
            return $.remoteDevices.loadFailed;
          })}
        </p>
      )}
      {rows.map((row) => {
        return <ComputerRow key={row.id} {...row} phone={phone} />;
      })}
      <Refresh busy={computers.state === "loading"} refresh={refresh} />
      <div className={surfaceVariants({ className: "min-w-0 p-4 sm:p-6" })}>
        <ComputerInstallOptions />
        <p className="mt-4 text-sm leading-5 text-muted-foreground">
          {t(($) => {
            return $.onboarding.developer.access;
          })}
        </p>
      </div>
      {!phone && (
        <Button
          variant="quiet"
          className="h-auto whitespace-normal py-2"
          onClick={() => {
            return go("phone");
          }}
        >
          {t(($) => {
            return $.onboarding.developer.oneComputer;
          })}
        </Button>
      )}
    </TargetLayout>
  );
}

export function DeveloperAppStep() {
  const { t } = useTranslation();
  const apps = useLastLoadable(developerConnectors$);
  const reload = useSet(reloadBuiltinConnectors$);
  const choose = useSet(chooseDeveloperTarget$);
  const target = useGet(developerTarget$);
  const items = apps.state === "hasData" ? apps.data : [];
  const slug = target?.kind === "app" ? target.slug : undefined;
  const selected = items.find((item) => {
    return item.slug === slug;
  });
  if (slug && selected?.connected) {
    return (
      <ClientPrompt
        text={t(($) => {
          return $.onboarding.developer.prompts[slug];
        })}
      />
    );
  }
  return (
    <TargetLayout
      title={t(($) => {
        return $.onboarding.developer.chooseApp;
      })}
      hint={t(($) => {
        return $.onboarding.developer.appAccess;
      })}
      ready={false}
    >
      {apps.state !== "loading" && items.length === 0 && (
        <p role="alert">
          {t(($) => {
            return $.connectors.catalog.directory.builtinLoadFailed;
          })}
        </p>
      )}
      {selected && slug ? (
        <OnboardingConnectorSetup
          variant="sheet"
          catalog$={developerConnectors$}
          connectorSlugs={[slug]}
        />
      ) : (
        developerApps.map((app) => {
          const item = items.find((candidate) => {
            return candidate.slug === app;
          });
          if (!item) {
            return null;
          }
          return (
            <GuideRow
              key={app}
              icon={<ConnectorIcon icon={item.icon} size={24} />}
              title={item.label}
              hint={
                <>
                  {t(($) => {
                    return $.onboarding.developer.tasks[app];
                  })}
                  {item.connected && (
                    <ConnectorEntryStatus
                      tone="success"
                      label={t(($) => {
                        return $.connectors.card.connected;
                      })}
                    />
                  )}
                </>
              }
              onClick={() => {
                return choose({ kind: "app", slug: app });
              }}
            />
          );
        })
      )}
      <Refresh busy={apps.state === "loading"} refresh={reload} />
    </TargetLayout>
  );
}
