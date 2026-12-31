import type {
  ConnectorDirectoryRow,
  PermissionDirectoryRow,
} from "@okouai/api-contracts/contracts/connector-sync";
export type AccountRow = ConnectorDirectoryRow;
export type PermissionRow = PermissionDirectoryRow;
export type AccountSnapshot = AccountRow[];
export type PermissionSnapshot = PermissionRow[];
