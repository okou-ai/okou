import type { RemoteDeviceRow } from "@okouai/api-contracts/contracts/remote-device-sync";

export type DeviceEventRow = RemoteDeviceRow;
export type DeviceSnapshotRows = Record<string, RemoteDeviceRow>;
