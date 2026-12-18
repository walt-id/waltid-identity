import { createHash, createPublicKey, verify } from "node:crypto";
import { readFile } from "node:fs/promises";

const [trustedKeyFile, receiptFile] = process.argv.slice(2);
if (!trustedKeyFile || !receiptFile || process.argv.length !== 4) {
  throw new Error("Usage: node verify-wallet-receipt.mjs TRUSTED_PUBLIC_JWK RECEIPT");
}
const trusted = JSON.parse(await readFile(trustedKeyFile, "utf8"));
const input = (await readFile(receiptFile, "utf8")).trim();
const compact = input.startsWith("{") ? JSON.parse(input).jws : input;
const parts = typeof compact === "string" ? compact.split(".") : [];
if (parts.length !== 3 || parts.some(p => !/^[A-Za-z0-9_-]+$/.test(p))) throw new Error("Invalid compact JWS");
const parse = part => JSON.parse(Buffer.from(part, "base64url").toString("utf8"));
const header = parse(parts[0]);
if (trusted.kty !== "EC" || trusted.crv !== "P-256" || trusted.d || header.crit ||
    header.typ !== "wallet-transaction-receipt+jwt" || header.alg !== "ES256") throw new Error("Invalid key or protected header");
const { crv, kty, x, y } = trusted;
const kid = createHash("sha256").update(JSON.stringify({ crv, kty, x, y })).digest("base64url");
const signature = Buffer.from(parts[2], "base64url");
if (header.kid !== kid || signature.length !== 64 || !verify("sha256", Buffer.from(parts[0] + "." + parts[1]),
    { key: createPublicKey({ key: trusted, format: "jwk" }), dsaEncoding: "ieee-p1363" }, signature)) {
  throw new Error("Receipt signature or signing key does not match");
}
const payload = parse(parts[1]);
if (payload.version !== 1 || !payload.transactionIdentifier || !payload.time) throw new Error("Invalid receipt claims");
process.stdout.write(JSON.stringify({ verified: true, version: 1, transactionIdentifier: payload.transactionIdentifier,
  time: payload.time, type: payload.transactionType, provenance: payload.provenance }) + "\n");
