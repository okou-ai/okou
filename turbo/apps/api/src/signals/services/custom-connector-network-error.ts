/** Local network authority failures are not application OAuth failures. */
export class CustomConnectorNetworkError extends Error {
  constructor() {
    super("Custom connector network authentication is unavailable");
    this.name = "CustomConnectorNetworkError";
  }
}
