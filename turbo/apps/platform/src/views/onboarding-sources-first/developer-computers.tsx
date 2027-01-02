import { useGet, useLastLoadable, useLoadable, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  Button,
  cn,
  Radio,
  RadioGroup,
  Tabs,
  TabsContent,
  TabsList,
  TabsTrigger,
} from "@okouai/ui";
import { buttonVariants } from "@okouai/ui/components/ui/button";
import {
  AlertTriangle,
  Check,
  Download,
  Laptop,
  LoaderCircle,
  LockKeyhole,
  Plus,
  SquareTerminal,
} from "lucide-react";
import {
  addDeveloperComputer$,
  addingDeveloperComputer$,
  continueWithDeveloperComputer$,
  developerComputers$,
  developerGuide$,
  developerInstallStarted$,
  developerPresenceSettled$,
  developerSystem$,
  selectDeveloperComputer$,
  selectDeveloperSystem$,
  selectedDeveloperComputer$,
  startDeveloperInstall$,
  type DeveloperComputer,
} from "../../signals/onboarding/developer-guide.ts";
import {
  desktopDownloadSupportStatus$,
  OKOU_DESKTOP_DOWNLOAD_URL,
} from "../../signals/okou-page/computer-use-hosts.ts";
import { invalidateRemoteDeviceDirectory$ } from "../../signals/remote-device-directory.ts";
import {
  ComplianceBadges,
  SecurityDetailsLink,
  useComplianceTitle,
} from "../components/compliance-badges.tsx";
import { ConnectorEntryStatus } from "../okou-page/components/settings/connector-entry-card.tsx";
import {
  GuideCard,
  GuideCommand,
  GuideLayout,
  guideInset,
} from "./developer-guide-parts.tsx";
import { GuidePreview, TaskScene } from "./developer-guide-visual.tsx";
import { stepSurface } from "./onboarding-step-parts.tsx";

const installCommand = "curl -fsSL https://node.okou.ai | sh";

function MacDownload() {
  const { t } = useTranslation();
  const support = useLoadable(desktopDownloadSupportStatus$);
  const started = useGet(developerInstallStarted$);
  const start = useSet(startDeveloperInstall$);
  if (started) {
    return (
      <Button disabled>
        <Check aria-hidden />
        {t(($) => {
          return $.onboarding.developer.computer.started;
        })}
      </Button>
    );
  }
  if (support.state === "hasData" && support.data === "unsupported-intel-mac") {
    return (
      <Button disabled>
        <AlertTriangle aria-hidden />
        {t(($) => {
          return $.chat.computerUse.unsupportedIntelMac;
        })}
      </Button>
    );
  }
  return (
    <a
      href={OKOU_DESKTOP_DOWNLOAD_URL}
      target="_blank"
      rel="noreferrer"
      onClick={start}
      className={buttonVariants({})}
    >
      <Download size={16} aria-hidden />
      {t(($) => {
        return $.chat.computerUse.downloadMacos;
      })}
    </a>
  );
}

function EncryptionNote() {
  const { t } = useTranslation();
  const title = useComplianceTitle();
  return (
    <section
      aria-label={title}
      className="@container mt-3 grid gap-0.5 rounded-surface bg-muted/60 px-4 py-2.5 sm:px-6"
    >
      <p className="flex items-center gap-1.5 text-xs leading-5 text-gray-700">
        <LockKeyhole
          aria-hidden
          className="size-3.5 shrink-0 text-muted-foreground"
        />
        <span className="min-w-0 flex-1">
          {t(($) => {
            return $.onboarding.developer.computer.encrypted;
          })}
        </span>
        <SecurityDetailsLink />
      </p>
      <ComplianceBadges
        quiet
        grouped
        className="hidden flex-wrap justify-between gap-x-4 @[500px]:flex [&_li>span]:text-xs [&_li>span]:leading-5 [&_svg]:size-3.5"
      />
    </section>
  );
}

function ComputerSetup() {
  const { t } = useTranslation();
  const phone = useGet(developerGuide$).goal === "phone";
  const system = useGet(developerSystem$);
  const select = useSet(selectDeveloperSystem$);
  const started = useGet(developerInstallStarted$);
  const start = useSet(startDeveloperInstall$);
  const question = t(($) => {
    return phone
      ? $.onboarding.developer.computer.systemPhone
      : $.onboarding.developer.computer.system;
  });
  const mac = system === "mac";
  return (
    <>
      <GuideCard>
        <h2 className="text-lg leading-6 font-medium">{question}</h2>
        <Tabs
          value={system}
          onValueChange={(value) => {
            if (value === "mac" || value === "linux") {
              select(value);
            }
          }}
          className="min-w-0"
        >
          <TabsList className="w-full" aria-label={question}>
            <TabsTrigger value="mac" className="grow">
              <Laptop aria-hidden className="size-4" />
              {t(($) => {
                return $.remoteDevices.mac;
              })}
            </TabsTrigger>
            <TabsTrigger value="linux" className="grow">
              <SquareTerminal aria-hidden className="size-4" />
              {t(($) => {
                return $.remoteDevices.linux;
              })}
            </TabsTrigger>
          </TabsList>
          <TabsContent value={system} className="mt-5">
            <div
              className={cn(guideInset, "grid min-h-28 content-center gap-3")}
            >
              <p className="leading-5 font-medium text-pretty">
                {t(($) => {
                  return mac
                    ? $.onboarding.developer.computer.installMac
                    : $.onboarding.developer.computer.installLinux;
                })}
              </p>
              {mac ? (
                <div className="flex min-h-9 items-center">
                  <MacDownload />
                </div>
              ) : (
                <div className="flex min-h-9 items-center [&>div]:flex-1">
                  <GuideCommand
                    text={installCommand}
                    label={t(($) => {
                      return $.remoteDevices.copyCommand;
                    })}
                    onCopied={start}
                  />
                </div>
              )}
            </div>
          </TabsContent>
        </Tabs>
        {/* Keep the line's room from the start, so nothing moves when it shows. */}
        <p
          role="status"
          className="flex min-h-10 items-start gap-2 text-sm leading-5 text-muted-foreground sm:min-h-5"
        >
          {started && (
            <>
              <LoaderCircle
                size={16}
                aria-hidden
                className="mt-0.5 shrink-0 motion-safe:animate-spin"
              />
              {t(($) => {
                return mac
                  ? $.onboarding.developer.computer.waitingMac
                  : $.onboarding.developer.computer.waitingLinux;
              })}
            </>
          )}
        </p>
      </GuideCard>
      <EncryptionNote />
    </>
  );
}

function ComputerCard({
  row,
  selected,
  phone,
}: {
  readonly row: DeveloperComputer;
  readonly selected: boolean;
  readonly phone: boolean;
}) {
  const { t } = useTranslation();
  const host = useLastLoadable(row.host$);
  const { supportsAgent, supportsTerminal, kind } = row.connection;
  const unsupported = phone && !(supportsAgent && supportsTerminal);
  const available = row.online === true && !unsupported;
  const note = unsupported
    ? t(($) => {
        return $.onboarding.developer.computer.update;
      })
    : row.online === false
      ? t(($) => {
          return $.onboarding.developer.computer.offline;
        })
      : row.online === null
        ? t(($) => {
            return $.onboarding.developer.computer.unknown;
          })
        : null;
  return (
    <label
      className={cn(
        stepSurface({ interactive: available, selected }),
        "flex min-w-0 cursor-default items-center gap-3 p-3 has-focus-visible:ring-2 has-focus-visible:ring-ring sm:flex-col sm:items-stretch",
      )}
    >
      <GuidePreview
        kind={kind === "desktop" ? "desktop" : "terminal"}
        className={cn(
          "max-sm:w-20 max-sm:shrink-0",
          !available && "opacity-50",
        )}
      />
      <span className="flex min-w-0 flex-1 items-start gap-3 sm:px-1 sm:pb-1">
        <span className="grid min-w-0 flex-1 gap-1">
          <span className="text-base leading-5 font-medium wrap-anywhere">
            {row.name}
          </span>
          <span className="flex flex-wrap items-center gap-x-3 text-sm leading-5 text-muted-foreground">
            {note ?? (
              <>
                {host.state === "hasData" && host.data?.osVersion}
                <ConnectorEntryStatus
                  tone="success"
                  label={t(($) => {
                    return $.remoteDevices.online;
                  })}
                />
              </>
            )}
          </span>
        </span>
        <Radio value={row.id} disabled={!available} className="mt-0.5" />
      </span>
    </label>
  );
}

function ComputerList({
  rows,
  selected,
}: {
  readonly rows: readonly DeveloperComputer[];
  readonly selected: DeveloperComputer | undefined;
}) {
  const { t } = useTranslation();
  const phone = useGet(developerGuide$).goal === "phone";
  const select = useSet(selectDeveloperComputer$);
  const add = useSet(addDeveloperComputer$);
  return (
    <div className="grid gap-3 sm:auto-rows-fr sm:grid-cols-2">
      <RadioGroup
        value={selected?.id ?? ""}
        aria-label={t(($) => {
          return $.remoteDevices.title;
        })}
        onValueChange={(value) => {
          const row = rows.find((item) => {
            return item.id === value;
          });
          if (row) {
            select(row);
          }
        }}
        className="contents"
      >
        {rows.map((row) => {
          return (
            <ComputerCard
              key={row.id}
              row={row}
              phone={phone}
              selected={row.id === selected?.id}
            />
          );
        })}
      </RadioGroup>
      <button
        type="button"
        onClick={() => {
          add(rows);
        }}
        className={stepSurface({
          interactive: true,
          className:
            "flex min-h-16 items-center justify-center gap-2 border-dashed p-4 text-sm font-medium shadow-none focus-visible:ring-2 focus-visible:ring-ring",
        })}
      >
        <Plus
          size={18}
          aria-hidden
          className="shrink-0 text-muted-foreground"
        />
        {t(($) => {
          return $.onboarding.developer.computer.add;
        })}
      </button>
    </div>
  );
}

export function DeveloperComputerStep() {
  const { t } = useTranslation();
  const { goal, client, self } = useGet(developerGuide$);
  const computers = useLastLoadable(developerComputers$);
  const setup = useLastLoadable(addingDeveloperComputer$);
  const chosen = useLastLoadable(selectedDeveloperComputer$);
  const proceed = useSet(continueWithDeveloperComputer$);
  const reload = useSet(invalidateRemoteDeviceDirectory$);
  const phone = goal === "phone";
  const failed = computers.state === "hasError";
  const rows = computers.state === "hasData" ? computers.data : [];
  const selected = chosen.state === "hasData" ? chosen.data : undefined;
  const settled = useGet(developerPresenceSettled$);
  const adding = setup.state === "hasData" && setup.data;
  const loading =
    computers.state === "loading" ||
    setup.state === "loading" ||
    (!adding && !settled);
  // With a single computer there is nothing to choose.
  const only = !adding && rows.length === 1 ? selected : undefined;
  const title = t(
    ($) => {
      return adding
        ? phone
          ? $.onboarding.developer.computer.connectPhone
          : $.onboarding.developer.computer.connect
        : only
          ? $.onboarding.developer.computer.ready
          : phone
            ? $.onboarding.developer.computer.choosePhone
            : $.onboarding.developer.computer.choose;
    },
    { name: only?.name },
  );
  const hint = t(
    ($) => {
      return adding
        ? phone
          ? $.onboarding.developer.computer.connectPhoneHint
          : $.onboarding.developer.computer.connectHint
        : phone
          ? only
            ? $.onboarding.developer.computer.readyPhoneHint
            : $.onboarding.developer.computer.choosePhoneHint
          : self
            ? only
              ? $.onboarding.developer.computer.readyHint
              : $.onboarding.developer.computer.chooseHint
            : only
              ? $.onboarding.developer.computer.readyAgentHint
              : $.onboarding.developer.computer.chooseAgentHint;
    },
    {
      client: t(($) => {
        return $.onboarding.developer.clients[client];
      }),
    },
  );
  const label = t(($) => {
    return phone
      ? $.onboarding.developer.computer.sessions
      : self
        ? $.onboarding.developer.computer.open
        : $.onboarding.developer.getPrompt;
  });
  return (
    <GuideLayout
      title={title}
      hint={hint}
      illustration={<TaskScene />}
      primary={
        loading || failed || adding
          ? undefined
          : {
              label,
              disabled: !selected,
              finish: self && !phone ? "panel" : undefined,
              onClick: () => {
                if (selected) {
                  proceed(selected);
                }
              },
            }
      }
    >
      {failed ? (
        <GuideCard>
          <p role="alert" className="text-sm text-muted-foreground">
            {t(($) => {
              return $.remoteDevices.loadFailed;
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
      ) : loading ? (
        <GuideLoading />
      ) : adding ? (
        <ComputerSetup />
      ) : (
        <ComputerList rows={rows} selected={selected} />
      )}
    </GuideLayout>
  );
}

export function GuideLoading() {
  const { t } = useTranslation();
  return (
    <div role="status" className="grid min-h-40 place-items-center">
      <LoaderCircle
        size={20}
        aria-label={t(($) => {
          return $.webTerminal.connecting;
        })}
        className="text-muted-foreground motion-safe:animate-spin"
      />
    </div>
  );
}
