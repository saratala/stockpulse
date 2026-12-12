// Dev-server proxy for the GoFin radar pages.
//
// The "proxy" field in package.json forwards API calls, but Create React App skips it
// for requests that accept text/html (it serves the SPA instead). The Radars page embeds
// GoFin's HTML pages from /api/v1/gofin/site/..., so those need an explicit proxy.
// Every other /api request keeps going through the package.json proxy.
const { createProxyMiddleware } = require('http-proxy-middleware');

const target = process.env.API_PROXY_TARGET || 'http://stockpulse-java-final:8181';

module.exports = function setupProxy(app) {
  app.use(
    '/api/v1/gofin/site',
    createProxyMiddleware({ target, changeOrigin: true, logLevel: 'warn' })
  );
};
