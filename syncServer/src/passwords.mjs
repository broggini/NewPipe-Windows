// SPDX-License-Identifier: GPL-3.0-or-later
// Stored as "iterations$salt$key" in unpadded base64url, PBKDF2-HMAC-SHA256 with a 256-bit key:
// the same format as the earlier Kotlin server, so its databases keep working.
import { createHash, pbkdf2, randomBytes, timingSafeEqual } from 'node:crypto';
import { promisify } from 'node:util';

const derive = promisify(pbkdf2);
const ITERATIONS = 600_000;
const KEY_BYTES = 32;

const encode = (bytes) => bytes.toString('base64url');

export async function hashPassword(password) {
  const salt = randomBytes(16);
  const key = await derive(password, salt, ITERATIONS, KEY_BYTES, 'sha256');
  return [ITERATIONS, encode(salt), encode(key)].join('$');
}

/** Compared against when a user does not exist, so that a wrong name takes just as long. */
let dummy;

export async function verifyPassword(password, stored) {
  dummy ??= await hashPassword('dummy');
  const [iterations, salt, key] = (stored ?? dummy).split('$');
  const expected = Buffer.from(key, 'base64url');
  const actual = await derive(password, Buffer.from(salt, 'base64url'), Number(iterations), expected.length, 'sha256');
  return timingSafeEqual(actual, expected) && stored != null;
}

export const newToken = () => encode(randomBytes(32));

/** Tokens are random enough for a plain hash. Only the hash is stored. */
export const hashToken = (token) => encode(createHash('sha256').update(token).digest());
