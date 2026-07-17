#!/usr/bin/env node
// partner-sink — the partner's webhook receiver. Verifies the HMAC signature,
// remembers everything it accepts, and has knobs to be slow or broken on purpose
// (that's its whole job: it plays the flaky downstream in the S5 labs).
//
//   POST /webhooks       receive a signed event (X-Webhook-Signature: sha256=<hex>)
//   GET  /events         everything received so far (id-deduped count included)
//   POST /admin/knobs    {"latencyMs": 2000, "failRate": 1.0}
//   POST /admin/reset    forget received events
//   GET  /health
//
// Zero dependencies; Node 18+. Env: PORT (9091), WEBHOOK_SECRET.

import { createServer } from 'node:http';
import { createHmac } from 'node:crypto';

const PORT = Number(process.env.PORT || 9091);
const SECRET = process.env.WEBHOOK_SECRET || 'whsec_demo_f3a9c2e8d1b4a7f0';

let latencyMs = 0;
let failRate = 0;
const received = [];               // every accepted delivery, in arrival order
const seenDeliveries = new Set();  // X-Webhook-Delivery ids — the consumer-side dedup

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

function respond(res, status, body) {
  const json = JSON.stringify(body);
  res.writeHead(status, { 'Content-Type': 'application/json' });
  res.end(json);
}

createServer(async (req, res) => {
  const chunks = [];
  for await (const chunk of req) chunks.push(chunk);
  const body = Buffer.concat(chunks).toString('utf8');

  if (req.method === 'GET' && req.url === '/health') {
    return respond(res, 200, { status: 'up', received: received.length });
  }
  if (req.method === 'POST' && req.url === '/admin/knobs') {
    const knobs = JSON.parse(body || '{}');
    if (knobs.latencyMs !== undefined) latencyMs = Number(knobs.latencyMs);
    if (knobs.failRate !== undefined) failRate = Number(knobs.failRate);
    console.log(`knobs set: latencyMs=${latencyMs}, failRate=${failRate}`);
    return respond(res, 200, { latencyMs, failRate });
  }
  if (req.method === 'POST' && req.url === '/admin/reset') {
    received.length = 0;
    seenDeliveries.clear();
    return respond(res, 200, { received: 0 });
  }
  if (req.method === 'GET' && req.url === '/events') {
    return respond(res, 200, { count: received.length, uniqueDeliveries: seenDeliveries.size, events: received });
  }

  if (req.method === 'POST' && req.url === '/webhooks') {
    if (latencyMs > 0) await sleep(latencyMs);
    if (Math.random() < failRate) {
      console.log('webhook REJECTED (failRate knob)');
      return respond(res, 500, { error: 'partner-sink is having a bad day (on purpose)' });
    }

    // verify the signature: recompute the HMAC over the raw body with the shared secret
    const expected = 'sha256=' + createHmac('sha256', SECRET).update(body).digest('hex');
    const got = req.headers['x-webhook-signature'];
    if (got !== expected) {
      console.log(`webhook REJECTED: bad signature (got ${got})`);
      return respond(res, 401, { error: 'signature verification failed' });
    }

    const deliveryId = req.headers['x-webhook-delivery'];
    const correlationId = req.headers['x-correlation-id'] || null;
    const duplicate = seenDeliveries.has(deliveryId);
    seenDeliveries.add(deliveryId);
    received.push({ deliveryId, correlationId, duplicate, event: JSON.parse(body), receivedAt: new Date().toISOString() });
    // the correlation id in OUR logs is the sender's trace crossing into this service
    console.log(`webhook accepted: delivery=${deliveryId} correlationId=${correlationId}${duplicate ? ' (DUPLICATE — deduped by id)' : ''} ${body}`);
    return respond(res, 200, { ok: true, duplicate });
  }

  respond(res, 404, { error: 'no route' });
}).listen(PORT, () => console.log(`partner-sink listening on ${PORT} (secret: ${SECRET.slice(0, 12)}…)`));
