// Serve a same-origin redirect so browser Fetch produces a real opaque redirect response.
config.plugins.push({
    "middleware:issuerRedirect": ["value", (request, response, next) => {
        if (request.url !== "/issuer-redirect") return next()
        response.writeHead(302, { Location: "/context.html" })
        response.end()
    }]
})
config.beforeMiddleware = [...(config.beforeMiddleware || []), "issuerRedirect"]
