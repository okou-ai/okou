import connectorSkillBundle from "./connector-skill-bundle.json";

export function seededSkillBundleArchive(
  archiveKey: string,
): Buffer | undefined {
  if (archiveKey === `bundles/v1/${connectorSkillBundle.sha256}.tar.gz`) {
    return Buffer.from(connectorSkillBundle.archiveBase64, "base64");
  }
  return undefined;
}
