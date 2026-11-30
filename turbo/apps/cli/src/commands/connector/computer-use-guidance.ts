import { COMPUTER_USE_REMOTE_DEVICE_GUIDANCE } from "@okouai/api-contracts/contracts/errors";

const COMPUTER_USE_CONNECTOR_SLUG = "computer-use";
const COMPUTER_USE_CAPABILITY = "computer-use:write";
const COMPUTER_USE_PATH_PREFIX = "/computer-use";
const COMPUTER_USE_PATH_PREFIX_WITH_SLASH = `${COMPUTER_USE_PATH_PREFIX}/`;

interface ComputerUsePermissionTarget {
  readonly connectorSlug: string;
  readonly path?: string;
  readonly permission?: string;
}

export function isComputerUsePermissionTarget(
  target: ComputerUsePermissionTarget,
): boolean {
  return (
    target.connectorSlug === COMPUTER_USE_CONNECTOR_SLUG ||
    target.permission === COMPUTER_USE_CAPABILITY ||
    target.path === COMPUTER_USE_PATH_PREFIX ||
    target.path?.startsWith(COMPUTER_USE_PATH_PREFIX_WITH_SLASH) === true
  );
}

export const computerUsePermissionGuidance = [
  "Computer Use access is not managed as a connector permission.",
  "Open Okou Desktop and make sure Computer Use is online.",
  `With Remote Devices enabled, use the device directory. ${COMPUTER_USE_REMOTE_DEVICE_GUIDANCE}`,
  "With Remote Devices disabled, select the Computer Use host for this chat or thread before starting a new Run.",
  "If the current Run lacks computer-use:write, start a new Run. Existing run tokens cannot be upgraded in place.",
  "Run `okou whoami` to confirm whether the current OKOU_TOKEN includes computer-use:write.",
] as const;

export function printComputerUsePermissionGuidance(): void {
  for (const line of computerUsePermissionGuidance) {
    console.log(line);
  }
}
