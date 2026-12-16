import { command } from "ccstate";
import {
  peopleContract,
  type PeopleForm,
  type PeopleListDetail,
} from "@okouai/api-contracts/contracts/people";
import {
  peopleFormRefUrl,
  peopleListRefUrl,
} from "@okouai/core/people-workspace";

import { badRequestMessage, conflict, notFound } from "../../lib/error";
import { env } from "../../lib/env";
import { organizationAuthContext$ } from "../auth/auth-context";
import { authRoute } from "../auth/auth-route";
import { bodyResultOf, pathParamsOf } from "../context/request";
import type { RouteEntry } from "../route-entry";
import {
  batchSelectPeopleListRows$,
  createPeopleForm$,
  createPeopleList$,
  dismissPeopleForm$,
  getPeopleForm$,
  getPeopleList$,
  listThreadPeopleLists$,
  submitPeopleForm$,
  updatePeopleList$,
  updatePeopleListRow$,
  upsertPeopleListRows$,
  type PeopleMutationResult,
} from "../services/people.service";

function formResponse(result: PeopleMutationResult<PeopleForm>) {
  switch (result.kind) {
    case "ok": {
      return {
        status: 200 as const,
        body: {
          formId: result.data.id,
          formUrl: peopleFormRefUrl(env("APP_URL"), result.data.id).href,
          form: result.data,
        },
      };
    }
    case "bad_request": {
      return badRequestMessage(result.message);
    }
    case "not_found": {
      return notFound(result.message);
    }
    case "conflict": {
      return conflict(result.message);
    }
  }
}

function listResponse(result: PeopleMutationResult<PeopleListDetail>) {
  switch (result.kind) {
    case "ok": {
      return {
        status: 200 as const,
        body: {
          listId: result.data.id,
          listUrl: peopleListRefUrl(env("APP_URL"), result.data.id).href,
          list: result.data,
        },
      };
    }
    case "bad_request": {
      return badRequestMessage(result.message);
    }
    case "not_found": {
      return notFound(result.message);
    }
    case "conflict": {
      return conflict(result.message);
    }
  }
}

const createFormBody$ = bodyResultOf(peopleContract.createForm);
const createFormInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(createFormBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(createPeopleForm$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...bodyResult.data,
  });
  signal.throwIfAborted();
  return formResponse(result);
});

const getFormParams$ = pathParamsOf(peopleContract.getForm);
const getFormInner$ = command(async ({ get, set }) => {
  const auth = get(organizationAuthContext$);
  const form = await set(getPeopleForm$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(getFormParams$),
  });
  return form === null
    ? notFound("People form not found")
    : {
        status: 200 as const,
        body: {
          formId: form.id,
          formUrl: peopleFormRefUrl(env("APP_URL"), form.id).href,
          form,
        },
      };
});

const submitFormParams$ = pathParamsOf(peopleContract.submitForm);
const submitFormBody$ = bodyResultOf(peopleContract.submitForm);
const submitFormInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(submitFormBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(submitPeopleForm$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(submitFormParams$),
    answers: bodyResult.data.answers,
  });
  signal.throwIfAborted();
  return formResponse(result);
});

const dismissFormParams$ = pathParamsOf(peopleContract.dismissForm);
const dismissFormInner$ = command(async ({ get, set }) => {
  const auth = get(organizationAuthContext$);
  const result = await set(dismissPeopleForm$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(dismissFormParams$),
  });
  return formResponse(result);
});

const createListBody$ = bodyResultOf(peopleContract.createList);
const createListInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(createListBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(createPeopleList$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...bodyResult.data,
  });
  signal.throwIfAborted();
  return listResponse(result);
});

const listThreadListsParams$ = pathParamsOf(peopleContract.listThreadLists);
const listThreadListsInner$ = command(async ({ get, set }) => {
  const auth = get(organizationAuthContext$);
  const lists = await set(listThreadPeopleLists$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(listThreadListsParams$),
  });
  return lists === null
    ? notFound("Chat thread not found")
    : { status: 200 as const, body: { lists } };
});

const getListParams$ = pathParamsOf(peopleContract.getList);
const getListInner$ = command(async ({ get, set }) => {
  const auth = get(organizationAuthContext$);
  const list = await set(getPeopleList$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(getListParams$),
  });
  return list === null
    ? notFound("People list not found")
    : {
        status: 200 as const,
        body: {
          listId: list.id,
          listUrl: peopleListRefUrl(env("APP_URL"), list.id).href,
          list,
        },
      };
});

const updateListParams$ = pathParamsOf(peopleContract.updateList);
const updateListBody$ = bodyResultOf(peopleContract.updateList);
const updateListInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(updateListBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(updatePeopleList$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(updateListParams$),
    ...bodyResult.data,
  });
  signal.throwIfAborted();
  return listResponse(result);
});

const upsertRowsParams$ = pathParamsOf(peopleContract.upsertRows);
const upsertRowsBody$ = bodyResultOf(peopleContract.upsertRows);
const upsertRowsInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(upsertRowsBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(upsertPeopleListRows$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(upsertRowsParams$),
    rows: bodyResult.data.rows,
  });
  signal.throwIfAborted();
  return listResponse(result);
});

const updateRowParams$ = pathParamsOf(peopleContract.updateRow);
const updateRowBody$ = bodyResultOf(peopleContract.updateRow);
const updateRowInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(updateRowBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(updatePeopleListRow$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(updateRowParams$),
    ...bodyResult.data,
  });
  signal.throwIfAborted();
  switch (result.kind) {
    case "ok": {
      return { status: 200 as const, body: { row: result.data } };
    }
    case "bad_request": {
      return badRequestMessage(result.message);
    }
    case "not_found": {
      return notFound(result.message);
    }
    case "conflict": {
      return conflict(result.message);
    }
  }
});

const batchSelectParams$ = pathParamsOf(peopleContract.batchSelectRows);
const batchSelectBody$ = bodyResultOf(peopleContract.batchSelectRows);
const batchSelectInner$ = command(async ({ get, set }, signal: AbortSignal) => {
  const auth = get(organizationAuthContext$);
  const bodyResult = await get(batchSelectBody$);
  signal.throwIfAborted();
  if (!bodyResult.ok) {
    return bodyResult.response;
  }
  const result = await set(batchSelectPeopleListRows$, {
    orgId: auth.orgId,
    userId: auth.userId,
    ...get(batchSelectParams$),
    rowIds: bodyResult.data.rowIds,
    isSelected: bodyResult.data.isSelected,
  });
  signal.throwIfAborted();
  switch (result.kind) {
    case "ok": {
      return { status: 200 as const, body: result.data };
    }
    case "bad_request": {
      return badRequestMessage(result.message);
    }
    case "not_found": {
      return notFound(result.message);
    }
    case "conflict": {
      return conflict(result.message);
    }
  }
});

const peopleAgentOrHumanAuth = Object.freeze({
  requireOrganization: true,
  missingOrganizationStatus: 401 as const,
  accept: Object.freeze(["session", "agent"] as const),
});

const peopleHumanAuth = Object.freeze({
  requireOrganization: true,
  missingOrganizationStatus: 401 as const,
  accept: Object.freeze(["session"] as const),
});

export const peopleRoutes: readonly RouteEntry[] = [
  {
    route: peopleContract.createForm,
    handler: authRoute(peopleAgentOrHumanAuth, createFormInner$),
  },
  {
    route: peopleContract.getForm,
    handler: authRoute(peopleAgentOrHumanAuth, getFormInner$),
  },
  {
    route: peopleContract.submitForm,
    handler: authRoute(peopleHumanAuth, submitFormInner$),
  },
  {
    route: peopleContract.dismissForm,
    handler: authRoute(peopleHumanAuth, dismissFormInner$),
  },
  {
    route: peopleContract.createList,
    handler: authRoute(peopleAgentOrHumanAuth, createListInner$),
  },
  {
    route: peopleContract.listThreadLists,
    handler: authRoute(peopleAgentOrHumanAuth, listThreadListsInner$),
  },
  {
    route: peopleContract.getList,
    handler: authRoute(peopleAgentOrHumanAuth, getListInner$),
  },
  {
    route: peopleContract.updateList,
    handler: authRoute(peopleAgentOrHumanAuth, updateListInner$),
  },
  {
    route: peopleContract.upsertRows,
    handler: authRoute(peopleAgentOrHumanAuth, upsertRowsInner$),
  },
  {
    route: peopleContract.updateRow,
    handler: authRoute(peopleAgentOrHumanAuth, updateRowInner$),
  },
  {
    route: peopleContract.batchSelectRows,
    handler: authRoute(peopleHumanAuth, batchSelectInner$),
  },
];
