'use strict';
// A TURN relay for testing calls on a development machine where coturn is not available.
// It accepts the same time-limited credentials the server issues (coturn "use-auth-secret").
// Not hardened: never expose it to an untrusted network.

const crypto = require('crypto');
const os = require('os');
const Turn = require('node-turn');
const Address = require('node-turn/lib/address');
const CONSTANTS = require('node-turn/lib/constants');
const ChannelBind = require('node-turn/lib/methods/channelBind');
const Transport = require('node-turn/lib/transport');

// node-turn 0.0.6 supports channels only halfway. It does not sign its answer to ChannelBind, so
// WebRTC discards the answer, keeps asking, and after 40 seconds drops the path, interrupting the
// call. And once a channel is accepted, it ignores the data sent on it. Both are repaired here.
const bindChannel = ChannelBind.prototype.channelBind;
ChannelBind.prototype.channelBind = function (msg, reply) {
  const { server } = this;
  const resolve = reply.resolve;
  reply.resolve = function (...args) {
    this.addAttribute('software', server.software);
    this.addAttribute('message-integrity');
    return resolve.apply(this, args);
  };
  return bindChannel.call(this, msg, reply);
};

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

// ChannelData from a client: two bytes of channel number (0x4000-0x7FFE), two of length, then data.
for (const socket of server.network.sockets) {
  socket.once('listening', () => {
    const local = socket.address();
    socket.on('message', (packet, from) => {
      if (packet.length < 4 || (packet[0] & 0xc0) !== 0x40) return;
      const transport = new Transport(
        CONSTANTS.TRANSPORT.PROTOCOL.UDP, new Address(from.address, from.port), new Address(local.address, local.port), socket,
      );
      const allocation = server.allocations[transport.get5Tuple()];
      const peer = allocation && allocation.channelBindings[packet.readUInt16BE(0)];
      const length = packet.readUInt16BE(2);
      if (!peer || length > packet.length - 4) return;
      allocation.permit(peer.address);
      allocation.sockets[0].send(packet.subarray(4, 4 + length), peer.port, peer.address, () => {});
    });
  });
}
console.log(`Development TURN relay on port ${port}, relaying through ${relayIp}`);
