import { createServer, request as requestHttp } from 'node:http';
import { request as requestHttps } from 'node:https';
import { readFile } from 'node:fs/promises';

const gateway = new URL(process.env.RECURRINGFLEX_GATEWAY_URL || 'http://127.0.0.1:8080');
if (!['http:', 'https:'].includes(gateway.protocol) ||
    gateway.username || gateway.password || gateway.pathname !== '/' || gateway.search || gateway.hash) {
  throw new Error('RECURRINGFLEX_GATEWAY_URL must be an HTTP or HTTPS origin.');
}

const port = Number(process.env.PORT || 5173);
const dashboard = '/recurringflex';
const assets = new Map(await Promise.all([
  [dashboard, 'index.html', 'text/html; charset=utf-8'],
  [dashboard + '/styles.css', 'styles.css', 'text/css; charset=utf-8'],
  [dashboard + '/app.js', 'app.js', 'text/javascript; charset=utf-8'],
].map(async ([route, file, type]) => [route, {
  type,
  body: await readFile(new URL(file, import.meta.url)),
}])));

const uuid = '[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}';
const apiRoutes = [
  [/^\/api\/auth\/(?:register|login)$/, ['POST']],
  [/^\/api\/users\/me$/, ['GET']],
  [/^\/api\/(?:plans|subscriptions)$/, ['GET', 'POST']],
  [new RegExp('^/api/plans/' + uuid + '$', 'i'), ['PUT', 'DELETE']],
  [new RegExp('^/api/subscriptions/' + uuid + '$', 'i'), ['GET']],
  [new RegExp('^/api/subscriptions/' + uuid + '/billing$', 'i'), ['PUT']],
  [new RegExp('^/api/subscriptions/' + uuid + '/(?:renew|cancel)$', 'i'), ['POST']],
];

function respond(response, status, detail) {
  response.writeHead(status, { 'Content-Type': 'application/problem+json' });
  response.end(JSON.stringify({ status, detail }));
}

function proxy(incoming, outgoing, path) {
  const headers = {};
  for (const name of ['accept', 'authorization', 'content-type', 'content-length']) {
    if (incoming.headers[name] !== undefined) headers[name] = incoming.headers[name];
  }

  const request = gateway.protocol === 'https:' ? requestHttps : requestHttp;
  const upstream = request(new URL(path, gateway), { method: incoming.method, headers }, (response) => {
    const type = response.headers['content-type'] || 'application/json';
    outgoing.writeHead(response.statusCode, { 'Content-Type': type });
    response.on('error', () => outgoing.destroy());
    response.pipe(outgoing);
  });

  upstream.setTimeout(15_000, () => upstream.destroy());
  upstream.on('error', () => {
    if (outgoing.headersSent) {
      outgoing.destroy();
    } else {
      respond(outgoing, 502, 'The RecurringFlex gateway could not be reached.');
    }
  });
  outgoing.on('close', () => {
    if (!outgoing.writableFinished) upstream.destroy();
  });
  incoming.on('error', () => upstream.destroy());
  incoming.pipe(upstream);
}

const server = createServer((incoming, outgoing) => {
  const path = incoming.url.split('?')[0];
  outgoing.setHeader('Cache-Control', 'no-store');
  outgoing.setHeader('X-Content-Type-Options', 'nosniff');
  outgoing.setHeader('Content-Security-Policy',
    "default-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'");

  if (['GET', 'HEAD'].includes(incoming.method)) {
    if (path === '/' || path === dashboard + '/') {
      outgoing.writeHead(302, { Location: dashboard }).end();
      return;
    }
    const asset = assets.get(path);
    if (asset) {
      outgoing.writeHead(200, { 'Content-Type': asset.type });
      outgoing.end(incoming.method === 'HEAD' ? undefined : asset.body);
      return;
    }
  }

  const route = apiRoutes.find(([pattern]) => pattern.test(path));
  if (!route) {
    respond(outgoing, 404, 'Resource not found.');
    return;
  }
  if (!route[1].includes(incoming.method)) {
    outgoing.setHeader('Allow', route[1].join(', '));
    respond(outgoing, 405, 'Method not allowed.');
    return;
  }
  proxy(incoming, outgoing, path);
});

server.listen(port, '127.0.0.1', () => {
  console.log('RecurringFlex dashboard http://127.0.0.1:' + server.address().port + dashboard);
});
