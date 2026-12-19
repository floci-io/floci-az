import assert from "node:assert/strict";
import { ConfidentialClientApplication } from "@azure/msal-node";
import { ConnectorClient, type AppCredentials } from "botframework-connector";

export const origin = process.env.FLOCI_AZ_ENDPOINT ?? "https://127.0.0.1:4577";
export const serviceUrl = origin + "/";
export const tenant = "00000000-0000-0000-0000-000000000002";
export const botId = "a1000000-0000-4000-8000-000000000001";
export const botSecret = "synthetic-notification-bot-secret";
const authority = `${origin}/${tenant}`;
const connectorScope = "https://api.botframework.com/.default";
export type Reference = { id: string; serviceUrl: string };

export function localAuthority(clientId: string, clientSecret: string) {
  return new ConfidentialClientApplication({
    auth: { authority, clientId, clientSecret, knownAuthorities: [new URL(origin).host] },
  });
}

export async function accessToken(msal: ConfidentialClientApplication, scope = connectorScope): Promise<string> {
  const result = await msal.acquireTokenByClientCredential({ scopes: [scope], skipCache: true });
  assert.ok(result?.accessToken);
  return result.accessToken;
}

export function connector(baseUri: string, token: () => Promise<string>) {
  assert.equal(baseUri, serviceUrl);
  const client = new ConnectorClient({
    async signRequest(request: Parameters<AppCredentials["signRequest"]>[0]) {
      assert.equal(new URL(request.url).origin, origin);
      request.headers.set("Authorization", `Bearer ${await token()}`);
      return request;
    },
  }, { baseUri });
  // The 4.23.3 compatibility transport ignores noRetryPolicy. Disable its modern pipeline policy
  // so this test observes and retries the first response explicitly.
  assert.equal(client["client"].pipeline.removePolicy({ name: "defaultRetryPolicy" }).length, 1);
  return client;
}
