import { createError } from "h3";

export async function fetchIssuerJson(url: string, authorization?: string): Promise<unknown> {
  const headers: Record<string, string> = { accept: "application/json" };
  if (authorization) headers.authorization = authorization;
  const response = await fetch(url, { headers });
  if (!response.ok) {
    throw createError({
      statusCode: response.status,
      statusMessage: `Issuer metadata request failed (${response.status})`,
    });
  }
  return response.json();
}
