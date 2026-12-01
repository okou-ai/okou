import {
  Select,
  SelectContent,
  SelectItem,
  SelectTrigger,
  SelectValue,
} from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import { useTranslation } from "react-i18next";
import {
  remoteDirectoryType$,
  setRemoteDirectoryType$,
  type RemoteDirectoryType,
} from "../../signals/okou-page/settings/remote-control-directory.ts";

export function RemoteDirectoryTypeFilter({
  networks = false,
}: {
  readonly networks?: boolean;
}) {
  const { t } = useTranslation();
  const type = useGet(remoteDirectoryType$);
  const setType = useSet(setRemoteDirectoryType$);
  const items: { value: RemoteDirectoryType; label: string }[] = [
    {
      value: "all",
      label: t(($) => {
        return $.activity.network.filter.allTypes;
      }),
    },
    ...(networks
      ? [
          {
            value: "tailscale" as const,
            label: t(($) => {
              return $.tailscale.title;
            }),
          },
          {
            value: "cloudflare" as const,
            label: t(($) => {
              return $.cloudflareAccess.title;
            }),
          },
        ]
      : [
          {
            value: "ssh" as const,
            label: t(($) => {
              return $.ssh.label;
            }),
          },
          {
            value: "vnc" as const,
            label: t(($) => {
              return $.vnc.label;
            }),
          },
        ]),
  ];
  return (
    <Select<RemoteDirectoryType>
      items={items}
      value={
        items.some((item) => {
          return item.value === type;
        })
          ? type
          : "all"
      }
      onValueChange={(value) => {
        if (value) {
          setType(value);
        }
      }}
    >
      <SelectTrigger
        className="w-auto max-w-full"
        aria-label={t(($) => {
          return $.connectors.catalog.remoteControl.type;
        })}
      >
        <SelectValue />
      </SelectTrigger>
      <SelectContent>
        {items.map((item) => {
          return (
            <SelectItem key={item.value} value={item.value}>
              {item.label}
            </SelectItem>
          );
        })}
      </SelectContent>
    </Select>
  );
}
