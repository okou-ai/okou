import { cn } from "@okouai/ui";
import { useGet, useSet } from "ccstate-react";
import {
  settingLanding$,
  settingLandingRef$,
  type SettingId,
} from "../../../../signals/okou-page/settings/settings-search.ts";

/**
 * Marks the setting a search result opened, then fades. It sits inside the row
 * it marks, which has to be `relative` and hold focus with `tabIndex={-1}`.
 */
export function SettingLanding({
  id,
  className,
}: {
  readonly id: SettingId;
  readonly className?: string;
}) {
  const landing = useGet(settingLanding$);
  const ref = useSet(settingLandingRef$);
  if (landing?.id !== id) {
    return null;
  }
  return (
    <span
      key={landing.revision}
      ref={ref}
      aria-hidden="true"
      data-setting-landed={id}
      className={cn(
        "pointer-events-none absolute -inset-x-3 inset-y-1 rounded-lg motion-safe:animate-setting-landed motion-reduce:bg-primary/10",
        className,
      )}
    />
  );
}
