// SPDX-License-Identifier: GPL-3.0-or-later
import { createServer } from 'node:http';
import { createServer as createEncryptedServer } from 'node:https';
import { verifyPassword } from './passwords.mjs';
import { InvalidRequest, readCredentials, readRestore, readUpload } from './profile.mjs';

const MAX_BODY = 32 * 1024 * 1024;
const MAX_NAME = 64;
const MAX_FAILURES = 10;
const LOCK_MS = 15 * 60 * 1000;
const MIN_PASSWORD = 8;

export const Registration = Object.freeze({
  /** Only the first account can be created over the network. The safe default. */
  FIRST: 'first',
  OPEN: 'open',
  CLOSED: 'closed',
});

class HttpError extends Error {
  constructor(code, message) {
    super(message);
    this.code = code;
  }
}

/** @returns what is wrong, or null */
export function checkNewAccount(name, password) {
  if (name.length === 0 || name.length > MAX_NAME) return 'Please choose a username';
  if (password.length < MIN_PASSWORD) return `The password needs at least ${MIN_PASSWORD} characters`;
  if (password.length > 1024) return 'The password is too long';
  return null;
}

export class Server {
  constructor(storage, registration = Registration.FIRST, now = Date.now) {
    this.storage = storage;
    this.registration = registration;
    this.now = now;
    this.failures = new Map();
    this.http = createServer((request, response) => this.handle(request, response));
    this.http.requestTimeout = 120_000;
  }

  /** @returns the port, useful when 0 was asked for */
  listen(port = 8787, host = '127.0.0.1') {
    return new Promise((resolve, reject) => {
      this.http.once('error', reject);
      this.http.listen(port, host, () => resolve(this.http.address().port));
    });
  }

  /** A second, encrypted entrance for the home network. @returns the port */
  listenEncrypted(port, host, { cert, key }) {
    this.https = createEncryptedServer({ cert, key }, (request, response) => this.handle(request, response));
    this.https.requestTimeout = 120_000;
    return new Promise((resolve, reject) => {
      this.https.once('error', reject);
      this.https.listen(port, host, () => resolve(this.https.address().port));
    });
  }

  async close() {
    await Promise.all([this.http, this.https].filter(Boolean).map((server) => {
      server.closeAllConnections?.();
      return new Promise((resolve) => server.close(() => resolve()));
    }));
  }

  async handle(request, response) {
    try {
      await this.route(request, response);
    } catch (error) {
      if (error instanceof HttpError) reply(response, error.code, { error: error.message });
      else if (error instanceof InvalidRequest) reply(response, 400, { error: 'The request is not valid' });
      else if (error?.code === 'ECONNRESET' || response.destroyed) { /* the device went away */ }
      else {
        console.error(error);
        reply(response, 500, { error: 'Internal server error' });
      }
    }
  }

  async route(request, response) {
    const path = new URL(request.url, 'http://localhost').pathname;
    const route = `${request.method} ${path}`;
    const storage = this.storage;
    switch (route) {
      case 'GET /api/v1/status':
        return reply(response, 200, { name: 'newpipe-sync', version: 1, registrationOpen: this.isRegistrationOpen() });

      case 'POST /api/v1/register':
        return this.register(request, response);

      case 'POST /api/v1/login':
        return this.login(request, response);

      case 'POST /api/v1/logout':
        this.user(request);
        storage.deleteToken(token(request));
        response.writeHead(204, HEADERS).end();
        return undefined;

      case 'GET /api/v1/profile':
        return replyRaw(response, 200, storage.profileJson(this.user(request)));

      case 'PUT /api/v1/profile': {
        const user = this.user(request);
        const upload = readUpload(await readBody(request));
        const saved = storage.save(user, upload.baseRevision, upload.device.slice(0, MAX_NAME), upload.profile);
        if (!saved) throw new HttpError(409, 'Another device has changed the profile');
        return reply(response, 200, saved);
      }

      case 'GET /api/v1/history':
        return reply(response, 200, storage.history(this.user(request)));

      case 'POST /api/v1/restore': {
        const user = this.user(request);
        const restore = readRestore(await readBody(request));
        const restored = storage.restore(user, restore.revision, restore.device.slice(0, MAX_NAME));
        if (!restored) throw new HttpError(404, `There is no revision ${restore.revision}`);
        return reply(response, 200, restored);
      }

      default:
        throw new HttpError(404, `Not found: ${route}`);
    }
  }

  isRegistrationOpen() {
    if (this.registration === Registration.OPEN) return true;
    if (this.registration === Registration.CLOSED) return false;
    return !this.storage.hasUsers();
  }

  async register(request, response) {
    if (!this.isRegistrationOpen()) throw new HttpError(403, 'This server does not accept new accounts');
    const credentials = readCredentials(await readBody(request));
    const name = credentials.username.trim();
    const problem = checkNewAccount(name, credentials.password);
    if (problem) throw new HttpError(400, problem);
    const user = await this.storage.createUser(name, credentials.password, this.registration === Registration.FIRST);
    if (!user) throw new HttpError(409, 'This username is already taken');
    this.openSession(response, user, credentials.device);
  }

  async login(request, response) {
    const credentials = readCredentials(await readBody(request));
    const name = credentials.username.trim();
    // Behind a proxy all requests come from one address, therefore the name is part of the key
    const source = `${request.socket.remoteAddress} ${name}`.toLowerCase();
    const recent = this.failures.get(source);
    if (recent && this.now() - recent.since < LOCK_MS && recent.count >= MAX_FAILURES) {
      throw new HttpError(429, 'Too many failed attempts, please wait 15 minutes');
    }
    const found = this.storage.findUser(name);
    if (!(await verifyPassword(credentials.password, found?.password))) {
      for (const [key, value] of this.failures) if (this.now() - value.since >= LOCK_MS) this.failures.delete(key);
      const old = this.failures.get(source);
      this.failures.set(source, old ? { since: old.since, count: old.count + 1 } : { since: this.now(), count: 1 });
      throw new HttpError(401, 'Wrong username or password');
    }
    this.failures.delete(source);
    this.openSession(response, found.user, credentials.device);
  }

  openSession(response, user, device) {
    const sessionToken = this.storage.createToken(user, device.slice(0, MAX_NAME));
    reply(response, 200, { username: user.name, token: sessionToken });
  }

  user(request) {
    const value = token(request);
    const user = value == null ? null : this.storage.userOfToken(value);
    if (!user) throw new HttpError(401, 'Please sign in again');
    return user;
  }
}

const HEADERS = { 'Cache-Control': 'no-store', 'X-Content-Type-Options': 'nosniff' };

function token(request) {
  const header = request.headers.authorization;
  return header?.startsWith('Bearer ') ? header.slice('Bearer '.length) : null;
}

async function readBody(request) {
  const chunks = [];
  let size = 0;
  for await (const chunk of request) {
    size += chunk.length;
    if (size > MAX_BODY) throw new HttpError(413, 'The profile is too large');
    chunks.push(chunk);
  }
  try {
    return JSON.parse(Buffer.concat(chunks).toString('utf8'));
  } catch {
    throw new InvalidRequest('The request is not valid');
  }
}

function reply(response, code, value) {
  replyRaw(response, code, JSON.stringify(value));
}

function replyRaw(response, code, json) {
  const body = Buffer.from(json, 'utf8');
  response.writeHead(code, {
    ...HEADERS,
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': body.length,
  });
  response.end(body);
}
