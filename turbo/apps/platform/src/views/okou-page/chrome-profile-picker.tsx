import { Checkbox, PopoverItem } from "@okouai/ui";
import { useSet } from "ccstate-react";
import { useLoadableSet } from "ccstate-react/experimental";
import { Globe, Check } from "lucide-react";
import { useTranslation } from "react-i18next";
import { listChromeProfiles$ } from "../../signals/node-tunnel-transport.ts";
import type { DeviceChip } from "../../signals/okou-page/composer-device-mention-node.ts";
import { useViewSignal } from "@okouai/ui/components/ui/view-lifetime";
import { detach, Reason } from "../../signals/utils.ts";

export function ChromeProfilePicker({
  chip,
  connectionId,
}: {
  readonly chip: DeviceChip;
  readonly connectionId: string;
}) {
  const { t } = useTranslation();
  const page = useViewSignal();
  const [result, load] = useLoadableSet(listChromeProfiles$);
  const select = useSet(chip.selectProfiles$);
  const profiles =
    result.state === "hasData"
      ? result.data.filter((p) => {
          return p.compatible;
        })
      : [];
  return (
    <div className="mt-1 border-t border-divider pt-1">
      <PopoverItem
        disabled={result.state === "loading"}
        onClick={() => {
          detach(load(connectionId, page), Reason.DomCallback);
        }}
      >
        <Globe />
        {t(($) => {
          return $.remoteDevices.chromeProfiles;
        })}
      </PopoverItem>
      {(result.state === "hasError" ||
        (result.state === "hasData" && !profiles.length)) && (
        <p className="px-2 py-1 text-xs text-muted-foreground" role="status">
          {t(($) => {
            return $.remoteDevices.chromeUnavailable;
          })}
        </p>
      )}
      {profiles.length > 0 && (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            event.stopPropagation();
            const selected = new Set(
              new FormData(event.currentTarget).getAll("profile"),
            );
            select(
              profiles
                .filter(({ profileId }) => {
                  return selected.has(profileId);
                })
                .map(({ profileId, name }) => {
                  return { profileId, name };
                }),
            );
          }}
        >
          <div className="max-h-48 overflow-y-auto">
            {profiles.map(({ profileId, name }) => {
              return (
                <label
                  key={profileId}
                  className="flex cursor-default items-center gap-2 rounded-md px-2 py-1.5 text-sm hover:bg-state-hover"
                >
                  <Checkbox
                    name="profile"
                    value={profileId}
                    defaultChecked={chip.chromeProfiles?.some((p) => {
                      return p.profileId === profileId;
                    })}
                  />
                  <span className="min-w-0 flex-1 truncate">{name}</span>
                  <span className="text-xs text-muted-foreground">
                    {profileId.slice(0, 6)}
                  </span>
                </label>
              );
            })}
          </div>
          <PopoverItem type="submit">
            <Check />
            {t(($) => {
              return $.remoteDevices.applyProfiles;
            })}
          </PopoverItem>
        </form>
      )}
    </div>
  );
}
