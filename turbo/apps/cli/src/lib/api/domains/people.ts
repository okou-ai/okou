import { initClient } from "@okouai/api-contracts/contracts/trpc-contract";
import {
  peopleContract,
  type CreatePeopleFormInput,
  type CreatePeopleListInput,
  type PeopleForm,
  type PeopleListDetail,
  type UpdatePeopleListInput,
  type UpsertPeopleListRowsInput,
} from "@okouai/api-contracts/contracts/people";

import { getClientConfig, handleError } from "../core/client-factory";

export interface PeopleFormApiResult {
  readonly formId: string;
  readonly formUrl: string;
  readonly form: PeopleForm;
}

export interface PeopleListApiResult {
  readonly listId: string;
  readonly listUrl: string;
  readonly list: PeopleListDetail;
}

export async function createPeopleForm(
  args: CreatePeopleFormInput,
): Promise<PeopleFormApiResult> {
  const client = initClient(peopleContract, await getClientConfig());
  const result = await client.createForm({ body: args });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to create people criteria form");
}

export async function getPeopleForm(
  formId: string,
): Promise<PeopleFormApiResult> {
  const client = initClient(peopleContract, await getClientConfig());
  const result = await client.getForm({ params: { formId } });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to read people criteria form");
}

export async function createPeopleList(
  args: CreatePeopleListInput,
): Promise<PeopleListApiResult> {
  const client = initClient(peopleContract, await getClientConfig());
  const result = await client.createList({ body: args });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to create people list");
}

export async function getPeopleList(
  listId: string,
): Promise<PeopleListApiResult> {
  const client = initClient(peopleContract, await getClientConfig());
  const result = await client.getList({ params: { listId } });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to read people list");
}

export async function updatePeopleList(
  listId: string,
  args: UpdatePeopleListInput,
): Promise<PeopleListApiResult> {
  const client = initClient(peopleContract, await getClientConfig());
  const result = await client.updateList({
    params: { listId },
    body: args,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to update people list");
}

export async function upsertPeopleListRows(
  listId: string,
  args: UpsertPeopleListRowsInput,
): Promise<PeopleListApiResult> {
  const client = initClient(peopleContract, await getClientConfig());
  const result = await client.upsertRows({
    params: { listId },
    body: args,
  });
  if (result.status === 200) {
    return result.body;
  }
  handleError(result, "Failed to upsert people list rows");
}
