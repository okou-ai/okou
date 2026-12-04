import {
  builtinTemplatesContract,
  type BuiltinTemplatesResponse,
} from "@okouai/api-contracts/contracts/builtin-templates";
import { buildBuiltinTemplatesResponse } from "@okouai/core/builtin-templates-catalog";
import { mockApi } from "../msw-contract.ts";

const mockBuiltinTemplates: BuiltinTemplatesResponse =
  buildBuiltinTemplatesResponse();

export const apiBuiltinTemplatesHandlers = [
  mockApi(builtinTemplatesContract.get, ({ respond }) => {
    return respond(200, mockBuiltinTemplates);
  }),
];
