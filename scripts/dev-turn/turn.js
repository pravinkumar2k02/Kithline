'use strict';
// A TURN relay for testing calls on a development machine where coturn is not available.
// It accepts the same time-limited credentials the server issues (coturn "use-auth-secret").
// Not hardened: never expose it to an untrusted network.

const crypto = require('crypto');
const os = require('os');
const Turn = require('node-turn');

const secret = process.env.TURN_SECRET;
if (!secret) {
  console.error('Set TURN_SECRET to the same value as KITHLINE_TURN_SECRET.');
  process.exit(1);
}

const lan = Object.values(os.networkInterfaces())
  .flat()
  .find((entry) => entry.family === 'IPv4' && !entry.internal && !entry.address.startsWith('169.254.'));
const relayIp = process.env.TURN_RELAY_IP || (lan ? lan.address : '127.0.0.1');
const port = Number(process.env.TURN_PORT || 3478);

// Passwords are derived on demand: base64(HMAC-SHA1(secret, "expiry:random")).
const credentials = new Proxy(
  {},
  {
    get(_target, username) {
      if (typeof username !== 'string') return undefined;
      const expiry = Number(username.split(':')[0]);
      if (!Number.isFinite(expiry) || expiry < Date.now() / 1000) return undefined;
      return crypto.createHmac('sha1', secret).update(username).digest('base64');
    },
  },
);

const server = new Turn({
  authMech: 'long-term',
  realm: 'kithline',
  credentials,
  listeningPort: port,
  listeningIps: ['127.0.0.1', relayIp].filter((value, index, all) => all.indexOf(value) === index),
  relayIps: [relayIp],
  debugLevel: process.env.TURN_DEBUG ? 'DEBUG' : 'ERROR',
});
server.start();
console.log(`Development TURN relay on port ${port}, relaying through ${relayIp}`);
