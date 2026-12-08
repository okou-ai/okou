import type { ReactNode } from "react";
import { useTranslation } from "react-i18next";
import { Terminal, Monitor } from "lucide-react";

export function RemoteConnectionSummary({
  connection,
  protocol,
  route,
  account,
  actions,
}: {
  readonly connection: {
    readonly displayName: string;
    readonly host: string;
    readonly port: number;
  };
  readonly protocol: "ssh" | "vnc";
  readonly route: ReactNode;
  readonly account?: string;
  readonly actions: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <div className="grid gap-6">
      <header className="flex min-w-0 items-center gap-3">
        <span className="shrink-0 rounded-xl bg-gray-50 p-3">
          {protocol === "ssh" ? (
            <Terminal size={20} aria-hidden />
          ) : (
            <Monitor size={20} aria-hidden />
          )}
        </span>
        <div className="grid min-w-0 flex-1 gap-1">
          <h2 className="break-words text-lg font-semibold">
            {connection.displayName}
          </h2>
          <p className="text-sm text-muted-foreground">
            {protocol.toUpperCase()} ·{" "}
            {t(($) => {
              return protocol === "ssh"
                ? $.remoteControlSetup.sshDescription
                : $.remoteControlSetup.vncDescription;
            })}
          </p>
        </div>
        {actions}
      </header>
      <dl className="divide-y divide-divider rounded-xl border border-divider bg-gray-50 px-3.5 text-sm">
        <div className="flex items-baseline justify-between gap-4 py-2.5">
          <dt className="shrink-0 text-muted-foreground">
            {t(($) => {
              return $.remoteControlSetup.address;
            })}
          </dt>
          <dd className="min-w-0 break-all text-right font-medium">
            {connection.host}:{connection.port}
          </dd>
        </div>
        <div className="flex items-baseline justify-between gap-4 py-2.5">
          <dt className="shrink-0 text-muted-foreground">
            {t(($) => {
              return $.remoteControlSetup.connectionSettings;
            })}
          </dt>
          <dd className="min-w-0 text-right font-medium">{route}</dd>
        </div>
        {account && (
          <div className="flex items-baseline justify-between gap-4 py-2.5">
            <dt className="shrink-0 text-muted-foreground">
              {t(($) => {
                return $.remoteControlSetup.loginHeading;
              })}
            </dt>
            <dd className="min-w-0 break-all text-right font-medium">
              {account}
            </dd>
          </div>
        )}
      </dl>
    </div>
  );
}
