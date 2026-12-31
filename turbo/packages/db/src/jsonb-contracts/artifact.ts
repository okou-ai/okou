import type {
  ArtifactDirectoryRow as DirectoryRow,
  UserArtifact,
} from "@okouai/api-contracts/contracts/artifact-sync";
/**
 * Static preview image for an artifact card. Kept as JSONB so the catalog can
 * grow richer thumbnail descriptors without a schema migration.
 */
export interface ArtifactThumbnail {
  readonly url: string;
}

export type ArtifactDirectoryRow = DirectoryRow;

export type UserArtifactSnapshot = UserArtifact[];
