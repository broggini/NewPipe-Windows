// SPDX-License-Identifier: GPL-3.0-or-later
// The cases of the earlier Kotlin ServerTest, plus the wire format details the apps rely on.
import assert from 'node:assert/strict';
import { mkdtempSync, rmSync, statSync } from 'node:fs';
import { request } from 'node:https';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { afterEach, beforeEach, test } from 'node:test';
import { checkCode, loadCertificate } from '../src/certificate.mjs';
import { Registration, Server } from '../src/server.mjs';
import { Storage } from '../src/storage.mjs';

let folder, storage, server, url, time;
const credentials = { username: 'me', password: 'correct horse', device: 'pc' };

beforeEach(async () => {
  folder = mkdtempSync(join(tmpdir(), 'newpipe-sync-test-'));
  time = 0;
  storage = new Storage(join(folder, 'sync.db'), () => time);
  server = new Server(storage, Registration.FIRST, () => time);
  url = `http://127.0.0.1:${await server.listen(0)}`;
});

afterEach(async () => {
  await server.close();
  storage.close();
  rmSync(folder, { recursive: true, force: true });
});

async function call(method, path, body, token) {
  const headers = {};
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  if (token) headers.Authorization = `Bearer ${token}`;
  const response = await fetch(url + path, {
    method, headers, body: body === undefined ? undefined : JSON.stringify(body),
  });
  const text = await response.text();
  return { status: response.status, body: text ? JSON.parse(text) : null };
}

const register = async (c = credentials) => (await call('POST', '/api/v1/register', c)).body.token;
const login = async (c = credentials) => (await call('POST', '/api/v1/login', c)).body.token;
const fetchProfile = async (t) => call('GET', '/api/v1/profile', undefined, t);
const upload = async (t, baseRevision, device, profile) =>
  call('PUT', '/api/v1/profile', { baseRevision, device, profile }, t);

/** What syncCore's SyncProfile with these subscriptions looks like after encoding. */
const profile = (...names) => ({
  schema: 1,
  subscriptions: names.map((n) => ({ serviceId: 0, url: `https://example.org/${n}`, name: n })),
  remotePlaylists: [],
  localPlaylists: [],
});

test('only the first account can be registered', async () => {
  assert.equal((await call('GET', '/api/v1/status')).body.registrationOpen, true);
  assert.equal((await call('POST', '/api/v1/register', { username: 'me', password: 'short' })).status, 400);
  const first = await call('POST', '/api/v1/register', credentials);
  assert.equal(first.status, 200);
  assert.equal(first.body.username, 'me');
  assert.equal((await call('GET', '/api/v1/status')).body.registrationOpen, false);
  assert.equal((await call('POST', '/api/v1/register', { username: 'you', password: 'long enough' })).status, 403);
});

test('uploads are only accepted on top of the newest revision', async () => {
  const token = await register();
  assert.deepEqual((await fetchProfile(token)).body, { revision: 0, profile: profile() });
  const saved = await upload(token, 0, 'pc', profile('a'));
  assert.equal(saved.status, 200);
  assert.deepEqual(saved.body, { revision: 1, createdAt: 0, device: 'pc', subscriptions: 1, playlists: 0 });
  assert.equal((await upload(token, 0, 'phone', profile('b'))).status, 409);
  assert.deepEqual((await fetchProfile(token)).body.profile, profile('a'));
  assert.equal((await upload(token, 1, 'phone', profile('a', 'ü'))).body.revision, 2);
  assert.deepEqual((await fetchProfile(token)).body.profile, profile('a', 'ü'));
});

test('accounts are separate and old revisions can be restored', async () => {
  const token = await register();
  await upload(token, 0, 'pc', profile('a'));
  await upload(token, 1, 'pc', profile());
  assert.ok(await storage.createUser('you', 'long enough'));
  const other = await login({ username: 'you', password: 'long enough' });
  assert.equal((await fetchProfile(other)).body.revision, 0);

  const user = storage.findUser('ME').user;
  assert.deepEqual(storage.history(user).map((r) => r.revision), [2, 1]);
  assert.deepEqual((await call('GET', '/api/v1/history', undefined, token)).body.map((r) => r.revision), [2, 1]);
  const restored = await call('POST', '/api/v1/restore', { revision: 1, device: 'server' }, token);
  assert.equal(restored.body.revision, 3);
  assert.equal(restored.body.subscriptions, 1);
  assert.deepEqual((await fetchProfile(token)).body.profile, profile('a'));
  assert.equal((await call('POST', '/api/v1/restore', { revision: 99 }, token)).status, 404);
});

test('sessions end with logout or password change', async () => {
  await register();
  const first = await login();
  const second = await login();
  assert.equal((await call('POST', '/api/v1/logout', undefined, first)).status, 204);
  assert.equal((await fetchProfile(first)).status, 401);
  assert.equal((await fetchProfile(second)).status, 200);
  await storage.setPassword('me', 'another password');
  assert.equal((await fetchProfile(second)).status, 401);
  assert.equal((await call('POST', '/api/v1/login', credentials)).status, 401);
  assert.equal((await fetchProfile('invalid')).status, 401);
});

test('password guessing is stopped', async () => {
  await register();
  for (let i = 0; i < 10; i++) {
    assert.equal((await call('POST', '/api/v1/login', { username: 'me', password: `guess ${i}` })).status, 401);
  }
  assert.equal((await call('POST', '/api/v1/login', credentials)).status, 429);
  time += 15 * 60 * 1000;
  assert.equal((await call('POST', '/api/v1/login', credentials)).status, 200);
});

test('profiles are read like SyncJson: defaults added, unknown keys and nulls dropped', async () => {
  const token = await register();
  await upload(token, 0, 'pc', {
    future: true,
    subscriptions: [{ serviceId: 0, url: 'u', avatarUrl: null, extra: 1 }],
    localPlaylists: [{ id: 'p', name: 'Mine', streams: [{ serviceId: 1, url: 's' }] }],
  });
  assert.deepEqual((await fetchProfile(token)).body.profile, {
    schema: 1,
    subscriptions: [{ serviceId: 0, url: 'u', name: '' }],
    remotePlaylists: [],
    localPlaylists: [{
      id: 'p',
      name: 'Mine',
      streams: [{ serviceId: 1, url: 's', title: '', streamType: 'VIDEO_STREAM', duration: -1, uploader: '' }],
    }],
  });
  assert.equal((await upload(token, 1, 'pc', { subscriptions: [{ url: 'no service' }] })).status, 400);
  assert.equal((await call('PUT', '/api/v1/profile', { device: 'pc' }, token)).status, 400);
  assert.equal((await call('GET', '/nothing')).status, 404);
});

test('only the newest 50 revisions are kept', async () => {
  const token = await register();
  for (let i = 0; i < 55; i++) await upload(token, i, 'pc', profile(`${i}`));
  const history = (await call('GET', '/api/v1/history', undefined, token)).body;
  assert.equal(history.length, 50);
  assert.equal(history[0].revision, 55);
  assert.equal(history.at(-1).revision, 6);
});

test('the home network gets an encrypted entrance with a certificate that stays the same', async () => {
  const file = join(folder, 'lan-certificate.json');
  const certificate = loadCertificate(file);
  assert.deepEqual(loadCertificate(file), certificate);
  if (process.platform !== 'win32') assert.equal(statSync(file).mode & 0o777, 0o600);
  assert.match(checkCode(certificate.cert), /^([0-9A-F]{4}-){3}[0-9A-F]{4}$/);

  const port = await server.listenEncrypted(0, '127.0.0.1', certificate);
  const status = await new Promise((resolve, reject) => {
    request({
      host: '127.0.0.1', port, path: '/api/v1/status', ca: certificate.cert, checkServerIdentity: () => undefined,
    }, async (response) => resolve(JSON.parse(Buffer.concat(await response.toArray()).toString())))
      .on('error', reject).end();
  });
  assert.equal(status.name, 'newpipe-sync');
  await assert.rejects(fetch(`http://127.0.0.1:${port}/api/v1/status`));
});
