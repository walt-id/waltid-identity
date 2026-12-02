import { defineNuxtConfig } from "nuxt/config";

const issuerProxyTarget = process.env.NUXT_ISSUER_PROXY_TARGET?.replace(/\/+$/, "");
const verifierProxyTarget = process.env.NUXT_VERIFIER_PROXY_TARGET?.replace(/\/+$/, "");

export default defineNuxtConfig({
  devtools: { enabled: true },
  ssr: false,
  compatibilityDate: "2024-07-26",
  app: {
    head: {
      meta: [
        {
          name: "viewport",
          content: "width=device-width, initial-scale=1",
        },
      ],
      link: [{ rel: "icon", href: "/favicon.ico" }],
    },
  },

  routeRules: {
    "/wallet-return/**": {
      headers: {
        "referrer-policy": "no-referrer",
        "cache-control": "no-store",
        "content-security-policy": "frame-ancestors 'none'; base-uri 'none'; object-src 'none'",
        "x-content-type-options": "nosniff",
      },
    },
  },

  modules: ["@nuxtjs/tailwindcss"],

  css: ["~/assets/css/main.css"],

  runtimeConfig: {
    public: {
      issuerBase:
        process.env.NUXT_PUBLIC_ISSUER_BASE ||
        (issuerProxyTarget ? "/issuer-api" : "http://localhost:7005"),
      verifierBase:
        process.env.NUXT_PUBLIC_VERIFIER_BASE ||
        (verifierProxyTarget ? "/verifier-api" : "http://localhost:7004"),
      walletUrl: process.env.NUXT_PUBLIC_WALLET_URL || "http://localhost:7101",
    },
  },

  typescript: {
    strict: true,
  },
});
