import {
  computerAccessHours,
  type ComputerAccessDuration,
} from "@okouai/api-contracts/validators/computer-access";
import { i18n } from "../i18n/index.ts";

export function computerDurationLabel(value: ComputerAccessDuration | "2h") {
  switch (value) {
    case "always": {
      return i18n.t(($) => {
        return $.settings.workspace.security.noLimit;
      });
    }
    case "1h": {
      return i18n.t(($) => {
        return $.authorization.permission.durationOptions.oneHour;
      });
    }
    case "2h": {
      return i18n.t(($) => {
        return $.authorization.permission.durationOptions.twoHours;
      });
    }
    case "24h": {
      return i18n.t(($) => {
        return $.authorization.permission.durationOptions.twentyFourHours;
      });
    }
    default: {
      return i18n.t(
        ($) => {
          return $.settings.workspace.security.computerDays;
        },
        { days: computerAccessHours[value] / 24 },
      );
    }
  }
}

export function allowDurationMenuLabel(value: ComputerAccessDuration | "2h") {
  if (value === "always") {
    return i18n.t(($) => {
      return $.connectors.permissions.allowDuration.always;
    });
  }
  return i18n.t(
    ($) => {
      return $.remoteDevices.allowDuration;
    },
    { duration: computerDurationLabel(value) },
  );
}
