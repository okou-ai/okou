import { uuid } from "zod";

export const PEOPLE_FORM_PATH = "/people/forms";
export const PEOPLE_LIST_PATH = "/people/lists";

export const PEOPLE_FORM_TITLE_LIMIT = 140;
export const PEOPLE_LIST_TITLE_LIMIT = 140;

const PEOPLE_FORM_ID_PARAM = "form";
const PEOPLE_LIST_ID_PARAM = "list";

/** Short, copyable portable action link for a dynamic people-search form. */
export function peopleFormRefUrl(origin: string, formId: string): URL {
  const url = new URL(PEOPLE_FORM_PATH, origin);
  url.searchParams.set(PEOPLE_FORM_ID_PARAM, uuid().parse(formId));
  return url;
}

export function parsePeopleFormRefParams(
  params: URLSearchParams,
  hash = "",
): string | null {
  const values = params.getAll(PEOPLE_FORM_ID_PARAM);
  if (hash || values.length !== 1 || [...params.keys()].length !== 1) {
    return null;
  }
  const parsed = uuid().safeParse(values[0]);
  return parsed.success ? parsed.data.toLowerCase() : null;
}

/** Short, copyable portable action link for a dynamic people list. */
export function peopleListRefUrl(origin: string, listId: string): URL {
  const url = new URL(PEOPLE_LIST_PATH, origin);
  url.searchParams.set(PEOPLE_LIST_ID_PARAM, uuid().parse(listId));
  return url;
}

export function parsePeopleListRefParams(
  params: URLSearchParams,
  hash = "",
): string | null {
  const values = params.getAll(PEOPLE_LIST_ID_PARAM);
  if (hash || values.length !== 1 || [...params.keys()].length !== 1) {
    return null;
  }
  const parsed = uuid().safeParse(values[0]);
  return parsed.success ? parsed.data.toLowerCase() : null;
}
