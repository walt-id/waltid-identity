// https://nuxt.com/docs/api/configuration/nuxt-config
import { fileURLToPath } from "node:url";

export default defineNuxtConfig({
    srcDir: "src",
    // Nitro needs the content snapshot outside node_modules to bundle it into the server.
    buildDir: ".nuxt",
    serverDir: "src/server",
    dir: { public: "src/public" },

    devtools: { enabled: true },

    // Add compatibility date as recommended
    compatibilityDate: '2025-08-29',

    modules: [
        "@nuxt/content",
        ["@unocss/nuxt", { autoImport: false }],
        "@nuxt/icon", // Updated from deprecated nuxt-icon
        // "nuxt-monaco-editor", // not used right now
        "@nuxt/image",
        "@vueuse/nuxt",
        "nuxt-security"
    ],

    security: {
        corsHandler: {
            origin: "*",
            methods: "*"
        },
        rateLimiter: false
    },

    // Add vite config to handle global issues
    vite: {
        ssr: { noExternal: ["unctx"] },
        define: {
            global: 'globalThis'
        }
    },

    content: {
        sources: {
            content: { driver: "fs", base: fileURLToPath(new URL("./src/content", import.meta.url)) }
        },
        highlight: {
            theme: "github-dark",
            preload: ["json", "kotlin", "http", "js", "ts", "md", "shell"]
        }
    },

    router: {
        options: {
            scrollBehaviorType: "smooth"
        }
    }
});
