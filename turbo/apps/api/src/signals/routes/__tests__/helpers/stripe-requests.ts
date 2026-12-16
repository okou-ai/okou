import { http, HttpResponse } from "msw";
import { server } from "../../../../mocks/server";

export function stripeGet(path: string, response: object) {
  server.use(
    http.get(`https://api.stripe.com/v1/${path}`, () => {
      return HttpResponse.json(response);
    }),
  );
}

export function stripePost(
  path: string,
  respond: (body: URLSearchParams) => object,
) {
  const requests: URLSearchParams[] = [];
  server.use(
    http.post(`https://api.stripe.com/v1/${path}`, async ({ request }) => {
      const body = new URLSearchParams(await request.text());
      requests.push(body);
      return HttpResponse.json(respond(body));
    }),
  );
  return requests;
}

export function stripeMetadata(body: URLSearchParams) {
  const metadata: Record<string, string> = {};
  for (const [key, value] of body) {
    const name = /^metadata\[([^\]]+)\]$/u.exec(key)?.[1];
    if (name) {
      metadata[name] = value;
    }
  }
  return metadata;
}
