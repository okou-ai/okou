import {
  ListGroup,
  ListGroupHeading,
  ListRow,
  type ListGroupHeadingProps,
  type ListGroupProps,
  type ListRowProps,
} from "@okouai/ui";
import type { SettingId } from "../../../../signals/okou-page/settings/settings-search.ts";
import { SettingLanding } from "./setting-landing.tsx";

/**
 * The shared list, plus the one thing only Settings has: `setting` is what
 * search calls the row, so a result can scroll to it and mark it.
 */
interface SearchableSetting {
  readonly setting?: SettingId;
}

export function SettingsGroup({
  setting,
  ...props
}: Omit<ListGroupProps, "marker"> & SearchableSetting) {
  return (
    <ListGroup
      {...props}
      marker={
        setting && (
          <SettingLanding id={setting} className="inset-0 rounded-[inherit]" />
        )
      }
    />
  );
}

export function SettingsGroupHeading({
  setting,
  ...props
}: Omit<ListGroupHeadingProps, "marker"> & SearchableSetting) {
  return (
    <ListGroupHeading
      {...props}
      marker={
        setting && (
          <SettingLanding id={setting} className="-inset-x-3 -inset-y-1" />
        )
      }
    />
  );
}

export function SettingsRow({
  setting,
  ...props
}: Omit<ListRowProps, "marker"> & SearchableSetting) {
  return (
    <ListRow {...props} marker={setting && <SettingLanding id={setting} />} />
  );
}
