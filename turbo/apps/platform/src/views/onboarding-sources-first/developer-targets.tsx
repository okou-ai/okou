import type { ReactNode } from "react";
import { useGet, useSet, useLastLoadable } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { pageSignal$ } from "../../signals/page-signal.ts";
import { detachedNavigateTo$ } from "../../signals/route.ts";
import { detach, Reason } from "../../signals/utils.ts";
import { finishPhoneOnboarding$ } from "../../signals/onboarding/onboarding-actions.ts";
import { useTranslation } from "react-i18next";
import {
  Button,
  IconButton,
  Tabs,
  TabsList,
  TabsTrigger,
  TabsContent,
  surfaceVariants,
} from "@okouai/ui";
import { Laptop, RefreshCw, ChevronDown, ChevronRight } from "lucide-react";
import { QRCodeSVG } from "qrcode.react";
import type { RemoteDeviceConnection } from "@okouai/api-contracts/contracts/remote-devices";
import { ROUTES } from "../../signals/route-paths.ts";
import { invalidateRemoteDeviceDirectory$ } from "../../signals/remote-device-directory.ts";
import { reloadBuiltinConnectors$ } from "../../signals/external/connectors.ts";
import {
  chooseDeveloperTarget$,
  developerApps,
  showingTaskPreview$,
  showTaskPreview$,
  type DeveloperApp,
  developerComputers$,
  developerConnectors$,
  developerGuide$,
  developerTarget$,
  finishDeveloperGuide$,
  navigateDeveloperGuide$,
} from "../../signals/onboarding/developer-guide.ts";
import { OnboardingConnectorSetup } from "../onboarding/onboarding-connectors.tsx";
import { GuidePath } from "./developer-guide-visual.tsx";
import { TaskExamples } from "./developer-examples.tsx";
import {
  channelIosAppIllustrationImg,
  computerUseInstallIllustrationImg,
  noConnectorImg,
} from "../okou-page/platform-assets.ts";
import { LinuxInstall } from "../okou-page/linux-install.tsx";
import { OKOU_DESKTOP_DOWNLOAD_URL } from "../../signals/okou-page/computer-use-hosts.ts";
import { DesktopDownload } from "../okou-page/computer-use-download-dialog.tsx";
import { ConnectorIcon } from "../okou-page/components/settings/connector-icons.tsx";
import { ConnectorEntryStatus } from "../okou-page/components/settings/connector-entry-card.tsx";
import { useDeviceHost } from "../okou-page/remote-device-directory.tsx";
import { OnboardingStepLayout } from "./onboarding-step-layout.tsx";
import { GuideRow, SetUpLater } from "./developer-guide-parts.tsx";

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
  const { goal, client } = useGet(developerGuide$);
  const target = useGet(developerTarget$);
  const choose = useSet(chooseDeveloperTarget$);
  const go = useSet(navigateDeveloperGuide$);
  const finish = useSet(finishDeveloperGuide$);
  const preview = useGet(showingTaskPreview$) && ready;
  const show = useSet(showTaskPreview$);
  const phone = goal === "phone";
  const scene = phone
    ? channelIosAppIllustrationImg
    : goal === "apps"
      ? noConnectorImg
      : computerUseInstallIllustrationImg;
  return (
    <OnboardingStepLayout
      currentStep={phone ? 1 : preview ? 4 : ready ? 3 : 2}
      totalSteps={phone ? 2 : 4}
      illustration={
        <GuidePath
          scene={scene}
          onSwitch={
            !phone && !target
              ? () => {
                  go(goal);
                }
              : undefined
          }
        />
      }
      title={title}
      description={hint}
      onBack={() => {
        if (preview) {
          show(false);
        } else if (target) {
          choose(null);
        } else {
          go(goal === "phone" ? null : goal);
        }
      }}
      primaryLabel={t(
        ($) => {
          return !ready
            ? $.onboarding.developer.later
            : preview
              ? $.onboarding.developer.tryAnother
              : $.onboarding.developer.preview;
        },
        {
          client: t(($) => {
            return $.onboarding.developer.clients[client];
          }),
        },
      )}
      onPrimary={() => {
        if (ready) {
          show(!preview);
        } else {
          finish();
        }
      }}
      secondaryLabel={
        ready
          ? t(($) => {
              return $.onboarding.developer.finish;
            })
          : undefined
      }
      onSecondary={ready ? finish : undefined}
      primaryAction={ready ? undefined : <SetUpLater />}
    >
      <div className="mx-auto grid w-full max-w-[640px] grid-cols-1 gap-3 wrap-anywhere sm:gap-4">
        {children}
      </div>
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
    <IconButton
      showTooltip
      aria-label={t(($) => {
        return $.onboarding.developer.refresh;
      })}
      className="shrink-0 text-muted-foreground hover:text-foreground"
      onClick={refresh}
      aria-busy={busy}
      disabled={busy}
    >
      <RefreshCw
        aria-hidden
        size={16}
        className={busy ? "animate-spin" : undefined}
      />
    </IconButton>
  );
}

function TargetHeader({
  title,
  children,
}: {
  readonly title: string;
  readonly children: ReactNode;
}) {
  return (
    <div className="flex items-center justify-between gap-3">
      <h2 className="text-lg font-medium">{title}</h2>
      {children}
    </div>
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
        ) : online ? (
          <ConnectorEntryStatus
            tone="success"
            label={t(($) => {
              return $.remoteDevices.online;
            })}
          />
        ) : (
          t(($) => {
            return $.onboarding.developer.unknown;
          })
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
      illustration={<GuidePath scene={channelIosAppIllustrationImg} />}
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
            "mx-auto grid w-full max-w-[540px] justify-items-center gap-5 p-6 text-center sm:gap-6 sm:p-10",
        })}
      >
        {ready ? (
          <>
            <QRCodeSVG
              value={url}
              size={224}
              className="size-44 sm:size-56"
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
            <span className="grid size-16 place-items-center rounded-xl bg-nested-fill sm:size-20">
              <Laptop aria-hidden className="size-8 sm:size-10" />
            </span>
            <p className="max-w-full text-xl font-medium wrap-anywhere">
              {name}
            </p>
          </>
        )}
        <p className="max-w-sm text-sm leading-6 text-muted-foreground sm:text-base">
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

function ClientPrompt({
  name,
  icon,
  app,
}: {
  readonly name: string;
  readonly icon: ReactNode;
  readonly app?: DeveloperApp;
}) {
  const { t } = useTranslation();
  const { client: key } = useGet(developerGuide$);
  const client = t(($) => {
    return $.onboarding.developer.clients[key];
  });
  const preview = useGet(showingTaskPreview$);
  return (
    <TargetLayout
      ready
      title={t(
        ($) => {
          return preview
            ? $.onboarding.developer.example
            : $.onboarding.developer.back;
        },
        { client },
      )}
      hint={t(
        ($) => {
          return preview
            ? $.onboarding.developer.exampleHint
            : $.onboarding.developer.send;
        },
        { client },
      )}
    >
      <TaskExamples name={name} icon={icon} app={app} />
    </TargetLayout>
  );
}

const disclosureClass =
  "flex min-h-11 items-center justify-between gap-3 py-2 text-sm font-medium text-muted-foreground underline-offset-4 hover:text-foreground hover:underline";

function DeveloperInstall() {
  const { t } = useTranslation();
  return (
    <div className="grid min-w-0 grid-cols-1 gap-5">
      <Tabs
        defaultValue="mac"
        className="min-w-0 [&_a]:h-auto [&_a]:min-h-8 [&_a]:max-w-full [&_a]:py-1 [&_a]:whitespace-normal [&_button]:max-w-full [&_button]:whitespace-normal"
      >
        <TabsList className="w-full">
          <TabsTrigger value="mac" className="grow">
            {t(($) => {
              return $.remoteDevices.mac;
            })}
          </TabsTrigger>
          <TabsTrigger value="linux" className="grow">
            {t(($) => {
              return $.remoteDevices.linux;
            })}
          </TabsTrigger>
        </TabsList>
        <TabsContent
          value="mac"
          className="mt-6 flex min-w-0 flex-wrap items-center gap-2"
        >
          <Laptop size={20} aria-hidden />
          <span className="text-base font-medium">
            {t(($) => {
              return $.works.apps.desktop.macos;
            })}
          </span>
          <DesktopDownload downloadUrl={OKOU_DESKTOP_DOWNLOAD_URL} />
        </TabsContent>
        <TabsContent
          value="linux"
          className="mt-6 min-w-0 [&_button]:h-auto [&_button]:min-h-8 [&_button]:py-1"
        >
          <LinuxInstall />
        </TabsContent>
      </Tabs>
      <details className="group border-t border-divider pt-2">
        <summary className={disclosureClass}>
          {t(($) => {
            return $.onboarding.developer.accessQuestion;
          })}
          <ChevronDown
            size={16}
            aria-hidden
            className="shrink-0 group-open:rotate-180"
          />
        </summary>
        <p className="pb-2 text-sm leading-6 text-muted-foreground">
          {t(($) => {
            return $.onboarding.developer.access;
          })}
        </p>
      </details>
    </div>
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
      <ClientPrompt name={selected.name} icon={<Laptop size={22} />} />
    );
  }
  const header = (
    <TargetHeader
      title={t(($) => {
        return $.remoteDevices.title;
      })}
    >
      <Refresh busy={computers.state === "loading"} refresh={refresh} />
    </TargetHeader>
  );
  const phoneLink = !phone && (
    <Button
      variant="quiet"
      className="h-auto min-h-11 justify-between gap-3 px-0 py-2 text-left whitespace-normal underline-offset-4 hover:bg-transparent hover:underline"
      onClick={() => {
        go("phone");
      }}
    >
      {t(($) => {
        return $.onboarding.developer.oneComputer;
      })}
      <ChevronRight aria-hidden />
    </Button>
  );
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
      {rows.length ? (
        <>
          {header}
          {rows.map((row) => {
            return <ComputerRow key={row.id} {...row} phone={phone} />;
          })}
          <div className="grid min-w-0 grid-cols-1">
            <details className="group/install">
              <summary className={disclosureClass}>
                {t(($) => {
                  return $.onboarding.developer.addComputer;
                })}
                <ChevronDown
                  aria-hidden
                  size={16}
                  className="shrink-0 group-open/install:rotate-180"
                />
              </summary>
              <div className="py-3">
                <DeveloperInstall />
              </div>
            </details>
            {phoneLink}
          </div>
        </>
      ) : (
        <div
          className={surfaceVariants({
            className: "grid min-w-0 grid-cols-1 p-5 sm:p-7",
          })}
        >
          <div className="mb-4">{header}</div>
          {computers.state === "hasError" && (
            <p role="alert" className="mb-4 text-sm text-muted-foreground">
              {t(($) => {
                return $.remoteDevices.loadFailed;
              })}
            </p>
          )}
          <DeveloperInstall />
          {phoneLink}
        </div>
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
  const refresh = <Refresh busy={apps.state === "loading"} refresh={reload} />;
  if (slug && selected?.connected) {
    return (
      <ClientPrompt
        name={selected.label}
        icon={<ConnectorIcon icon={selected.icon} size={24} />}
        app={slug}
      />
    );
  }
  return (
    <TargetLayout
      title={
        selected
          ? t(
              ($) => {
                return $.connectors.card.connectAria;
              },
              { connector: selected.label },
            )
          : t(($) => {
              return $.onboarding.developer.chooseApp;
            })
      }
      hint={t(($) => {
        return slug && selected
          ? $.onboarding.developer.tasks[slug]
          : $.onboarding.developer.appAccess;
      })}
      ready={false}
    >
      {!selected && (
        <TargetHeader
          title={t(($) => {
            return $.onboarding.developer.appsLabel;
          })}
        >
          {refresh}
        </TargetHeader>
      )}
      {apps.state !== "loading" && items.length === 0 && (
        <p role="alert">
          {t(($) => {
            return $.connectors.catalog.directory.builtinLoadFailed;
          })}
        </p>
      )}
      {selected && slug ? (
        <div
          className={surfaceVariants({
            className: "grid min-w-0 grid-cols-1 gap-5 p-5 sm:p-7",
          })}
        >
          <div>
            <TargetHeader
              title={t(($) => {
                return $.connectors.card.reviewPermissions;
              })}
            >
              {refresh}
            </TargetHeader>
            <p className="mt-1 text-sm leading-6 text-muted-foreground">
              {t(($) => {
                return $.onboarding.developer.permission;
              })}
            </p>
          </div>
          <OnboardingConnectorSetup
            variant="sheet"
            catalog$={developerConnectors$}
            connectorSlugs={[slug]}
          />
        </div>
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
    </TargetLayout>
  );
}
