// SPDX-License-Identifier: GPL-3.0-or-later
// A certificate for the home network, where no public authority can issue one. The apps remember it at the
// sign-in and accept no other one afterwards, so its name and dates do not matter.
import { createHash, generateKeyPairSync, randomBytes, sign, X509Certificate } from 'node:crypto';
import { existsSync, readFileSync, renameSync, writeFileSync } from 'node:fs';

function der(tag, ...parts) {
  const body = Buffer.concat(parts);
  if (body.length < 0x80) return Buffer.concat([Buffer.from([tag, body.length]), body]);
  const length = Buffer.from(body.length.toString(16).padStart(body.length > 0xff ? 4 : 2, '0'), 'hex');
  return Buffer.concat([Buffer.from([tag, 0x80 | length.length]), length, body]);
}
const sequence = (...parts) => der(0x30, ...parts);
const time = (text) => der(0x17, Buffer.from(text));

const ECDSA_WITH_SHA256 = sequence(der(0x06, Buffer.from('2a8648ce3d040302', 'hex')));
const NAME = sequence(der(0x31, sequence(
  der(0x06, Buffer.from('550403', 'hex')),
  der(0x0c, Buffer.from('NewPipe sync server')),
)));

export function createCertificate() {
  const { publicKey, privateKey } = generateKeyPairSync('ec', { namedCurve: 'P-256' });
  const serial = randomBytes(16);
  serial[0] = (serial[0] & 0x3f) | 0x40; // Positive and without leading zeros
  const content = sequence(
    der(0x02, serial),
    ECDSA_WITH_SHA256,
    NAME,
    sequence(time('200101000000Z'), time('491231235959Z')),
    NAME,
    publicKey.export({ type: 'spki', format: 'der' }),
  );
  const signature = der(0x03, Buffer.from([0]), sign('sha256', content, privateKey));
  const certificate = new X509Certificate(sequence(content, ECDSA_WITH_SHA256, signature));
  return { cert: certificate.toString(), key: privateKey.export({ type: 'pkcs8', format: 'pem' }) };
}

/** Creates the certificate once. The apps have to sign in again if the file is lost. */
export function loadCertificate(file) {
  if (!existsSync(file)) {
    writeFileSync(`${file}.new`, JSON.stringify(createCertificate()), { mode: 0o600 });
    renameSync(`${file}.new`, file);
  }
  return JSON.parse(readFileSync(file, 'utf8'));
}

/** What the apps show before the first sign-in, the same as SyncClient.checkCode. */
export function checkCode(cert) {
  const hash = createHash('sha256').update(new X509Certificate(cert).raw).digest('hex');
  return hash.slice(0, 16).toUpperCase().match(/.{4}/g).join('-');
}
