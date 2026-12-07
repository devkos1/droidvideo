'use strict';
const crypto = require('node:crypto');
const net = require('node:net');

function derLen(length) {
  if (length < 0x80) return Buffer.from([length]);
  const bytes = [];
  let n = length;
  while (n > 0) { bytes.unshift(n & 0xff); n >>= 8; }
  return Buffer.from([0x80 | bytes.length, ...bytes]);
}

function derTag(tag, content) {
  const buf = Buffer.isBuffer(content) ? content : Buffer.concat(content);
  return Buffer.concat([Buffer.from([tag]), derLen(buf.length), buf]);
}

function derInt(buf) {
  let start = 0;
  while (start < buf.length - 1 && buf[start] === 0 && (buf[start + 1] & 0x80) === 0) start++;
  let slice = buf.subarray(start);
  if (slice[0] & 0x80) slice = Buffer.concat([Buffer.from([0]), slice]);
  return derTag(0x02, slice);
}

function derOid(oid) {
  const parts = oid.split('.').map(Number);
  const out = [parts[0] * 40 + parts[1]];
  for (let i = 2; i < parts.length; i++) {
    let v = parts[i];
    const tmp = [v & 0x7f];
    while ((v >>= 7) > 0) tmp.unshift((v & 0x7f) | 0x80);
    out.push(...tmp);
  }
  return derTag(0x06, Buffer.from(out));
}

function derBitString(buf) {
  return derTag(0x03, Buffer.concat([Buffer.from([0]), buf]));
}

function derUtcTime(date) {
  const pad = n => String(n).padStart(2, '0');
  const y = String(date.getUTCFullYear()).slice(-2);
  const s = `${y}${pad(date.getUTCMonth() + 1)}${pad(date.getUTCDate())}${pad(date.getUTCHours())}${pad(date.getUTCMinutes())}${pad(date.getUTCSeconds())}Z`;
  return derTag(0x17, Buffer.from(s, 'ascii'));
}

function derName(cn) {
  return derTag(0x30, [
    derTag(0x31, [
      derTag(0x30, [derOid('2.5.4.3'), derTag(0x0c, Buffer.from(cn, 'utf8'))])
    ])
  ]);
}

function derExt(oid, critical, valueDer) {
  const parts = [derOid(oid)];
  if (critical) parts.push(Buffer.from([0x01, 0x01, 0xff]));
  parts.push(derTag(0x04, valueDer));
  return derTag(0x30, parts);
}

/**
 * Generates a self-signed ECDSA P-256 X.509 v3 certificate in pure Node.js (zero OpenSSL CLI).
 * Includes IP SANs for all provided local IPv4 addresses so iOS Safari accepts HTTPS + WSS.
 */
function createSelfSignedCert(ips = ['127.0.0.1']) {
  const { privateKey, publicKey } = crypto.generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
  const keyPem = privateKey.export({ type: 'pkcs8', format: 'pem' });
  const spkiDer = publicKey.export({ type: 'spki', format: 'der' });

  const serial = crypto.randomBytes(16);
  serial[0] &= 0x7f;
  if (serial[0] === 0) serial[0] = 1;

  // ecdsa-with-SHA256 = 1.2.840.10045.4.3.2
  const sigAlg = derTag(0x30, [derOid('1.2.840.10045.4.3.2')]);
  const now = new Date(Date.now() - 60 * 60 * 1000);
  const later = new Date(Date.now() + 800 * 24 * 60 * 60 * 1000); // ~2.2 years (within Apple TLS limits)
  const subject = derName('DroidVideo Local Camera');

  const uniqueIps = [...new Set(['127.0.0.1', ...ips.filter(ip => net.isIP(ip) === 4)])];
  const sanEntries = [
    derTag(0x82, Buffer.from('droidvideo.local', 'ascii')),
    ...uniqueIps.map(ip => derTag(0x87, Buffer.from(ip.split('.').map(Number))))
  ];

  // basicConstraints (2.5.29.19), keyUsage (2.5.29.15: digitalSignature), extKeyUsage (2.5.29.37: serverAuth), subjectAltName (2.5.29.17)
  const extensions = derTag(0xa3, [
    derTag(0x30, [
      derExt('2.5.29.19', true, derTag(0x30, [])),
      derExt('2.5.29.15', true, derTag(0x03, Buffer.from([0x07, 0x80]))),
      derExt('2.5.29.37', false, derTag(0x30, [derOid('1.3.6.1.5.5.7.3.1')])),
      derExt('2.5.29.17', false, derTag(0x30, sanEntries))
    ])
  ]);

  const tbs = derTag(0x30, [
    derTag(0xa0, [derInt(Buffer.from([2]))]), // v3
    derInt(serial),
    sigAlg,
    subject,
    derTag(0x30, [derUtcTime(now), derUtcTime(later)]),
    subject,
    spkiDer,
    extensions
  ]);

  const signature = crypto.sign('sha256', tbs, privateKey);
  const certDer = derTag(0x30, [tbs, sigAlg, derBitString(signature)]);
  const b64 = certDer.toString('base64').match(/.{1,64}/g).join('\n');
  const certPem = `-----BEGIN CERTIFICATE-----\n${b64}\n-----END CERTIFICATE-----\n`;
  const fingerprint = crypto.createHash('sha256').update(certDer).digest('hex');

  return { key: keyPem, cert: certPem, fingerprint, ips: uniqueIps };
}

module.exports = { createSelfSignedCert };
