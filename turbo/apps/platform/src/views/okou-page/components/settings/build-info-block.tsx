import { LoadingSkeleton } from "../../../components/loading-skeleton.tsx";
import { useLoadable } from "ccstate-react";
import { useTranslation } from "react-i18next";
import type { ReactNode } from "react";

import { getBuildCommitSha } from "../../../../lib/build-info.ts";
import { backendBuildInfo$ } from "../../../../signals/okou-page/settings/build-info.ts";
import { SettingsGroup, SettingsRow } from "./settings-list.tsx";

function formatBuildInfoValue(
  value: string | null | undefined,
  unavailable: string,
): string {
  return value ?? unavailable;
}

function BuildInfoTarget({
  title,
  version,
  commitSha,
}: {
  readonly title: string;
  readonly version: ReactNode;
  readonly commitSha: ReactNode;
}) {
  const { t } = useTranslation();

  return (
    <SettingsRow
      title={title}
      description={
        <span className="flex flex-wrap items-baseline gap-x-1.5">
          <span>
            {t(($) => {
              return $.settings.buildInfo.commitSha;
            })}
          </span>
          <code className="min-w-0 font-mono text-xs break-all mac-window:select-text">
            {commitSha}
          </code>
        </span>
      }
    >
      <code className="font-mono text-xs text-foreground mac-window:select-text">
        {version}
      </code>
    </SettingsRow>
  );
}

export function BuildInfoBlock() {
  const { t } = useTranslation();
  const backendBuildInfoLoadable = useLoadable(backendBuildInfo$);
  const loading = backendBuildInfoLoadable.state === "loading";
  const backendBuildInfo =
    backendBuildInfoLoadable.state === "hasData"
      ? backendBuildInfoLoadable.data
      : null;
  const unavailable = t(($) => {
    return $.settings.buildInfo.unavailable;
  });
  const loadingLabel = t(($) => {
    return $.settings.buildInfo.loading;
  });
  const frontendCommitSha = formatBuildInfoValue(
    getBuildCommitSha(),
    unavailable,
  );
  const frontendVersion = formatBuildInfoValue(
    __OKOU_APP_VERSION__,
    unavailable,
  );
  const backendCommitSha = loading ? (
    <LoadingSkeleton variant="text" label={loadingLabel} />
  ) : (
    formatBuildInfoValue(backendBuildInfo?.backendCommitSha, unavailable)
  );
  const backendVersion = loading ? (
    <LoadingSkeleton variant="text" label={loadingLabel} className="w-16" />
  ) : (
    formatBuildInfoValue(backendBuildInfo?.backendVersion, unavailable)
  );

  return (
    <SettingsGroup
      setting="build-info"
      title={t(($) => {
        return $.settings.buildInfo.title;
      })}
    >
      <BuildInfoTarget
        title={t(($) => {
          return $.settings.buildInfo.frontend;
        })}
        version={frontendVersion}
        commitSha={frontendCommitSha}
      />
      <BuildInfoTarget
        title={t(($) => {
          return $.settings.buildInfo.backend;
        })}
        version={backendVersion}
        commitSha={backendCommitSha}
      />
    </SettingsGroup>
  );
}
