import { runResourcesContract } from "@okouai/api-contracts/contracts/run-resources";
import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import { uuid } from "zod";
import { getClientConfig, handleError } from "../core/client-factory";

export async function getCatalogReference(id: string) {
  const client = initClient(runResourcesContract, await getClientConfig());
  const result = await client.artifact({
    params: { artifactId: uuid().parse(id) },
  });
  if (result.status === 200) return result.body.reference;
  handleError(result, "Artifact unavailable");
}

export async function getTemplateDownload(
  id: string,
  kind: "custom" | "presentation",
) {
  const client = initClient(runResourcesContract, await getClientConfig());
  const result = await client.template({
    params: { templateId: uuid().parse(id), kind },
  });
  if (result.status === 200) return result.body;
  handleError(result, "Template unavailable");
}
