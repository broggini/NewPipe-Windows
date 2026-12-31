#!/usr/bin/env node
// SPDX-License-Identifier: GPL-3.0-or-later
import { join } from 'node:path';
import { createInterface } from 'node:readline';
import { checkCode, loadCertificate } from './certificate.mjs';
import { checkNewAccount, Registration, Server } from './server.mjs';
import { Storage } from './storage.mjs';

const USAGE = `Usage:
  node src/main.mjs                         start the server
  node src/main.mjs add-user NAME           create an account
  node src/main.mjs set-password NAME       change a password and sign out all devices
  node src/main.mjs delete-user NAME        delete an account with everything in it

Passwords are read from standard input.

Environment:
  NEWPIPE_SYNC_HOST          address to listen on (default 127.0.0.1)
  NEWPIPE_SYNC_PORT          port to listen on (default 8787, 0 picks a free one)
  NEWPIPE_SYNC_LAN_PORT      also listen on this port for the home network, encrypted (8788 is what the
                             Android app expects; off by default)
  NEWPIPE_SYNC_LAN_HOST      address for that (default 0.0.0.0)
  NEWPIPE_SYNC_DATA          data folder (default ./data)
  NEWPIPE_SYNC_REGISTRATION  first: only the first account can be created from the apps (default)
                             open: anybody who can reach the server can create an account
                             closed: accounts can only be created with add-user`;

function fail(message) {
  console.error(message);
  process.exit(1);
}

async function readPassword() {
  if (process.stdin.isTTY) process.stderr.write('Password: ');
  const lines = createInterface({ input: process.stdin, terminal: false });
  for await (const line of lines) {
    lines.close();
    return line;
  }
  return fail('No password given');
}

const env = process.env;
const args = process.argv.slice(2);
const known = args.length === 0 || (args.length === 2 && ['add-user', 'set-password', 'delete-user'].includes(args[0]));
if (!known) fail(USAGE);
const data = env.NEWPIPE_SYNC_DATA ?? 'data';
const storage = new Storage(join(data, 'sync.db'));

if (args.length === 0) {
  const registration = (env.NEWPIPE_SYNC_REGISTRATION ?? Registration.FIRST).toLowerCase();
  if (!Object.values(Registration).includes(registration)) fail(USAGE);
  const host = env.NEWPIPE_SYNC_HOST ?? '127.0.0.1';
  const server = new Server(storage, registration);
  const port = await server.listen(Number(env.NEWPIPE_SYNC_PORT ?? 8787), host);
  let lanMessage;
  if (env.NEWPIPE_SYNC_LAN_PORT) {
    const certificate = loadCertificate(join(data, 'lan-certificate.json'));
    const lanHost = env.NEWPIPE_SYNC_LAN_HOST ?? '0.0.0.0';
    const lanPort = await server.listenEncrypted(Number(env.NEWPIPE_SYNC_LAN_PORT), lanHost, certificate);
    lanMessage = `Encrypted for the home network on ${lanHost}:${lanPort}, check code ${checkCode(certificate.cert)}`;
  }
  const stop = async () => {
    await server.close();
    storage.close();
    process.exit(0);
  };
  process.on('SIGTERM', stop);
  process.on('SIGINT', stop);
  console.log(`NewPipe sync server listening on ${host}:${port}`);
  if (lanMessage) console.log(lanMessage);
} else if (args.length === 2 && args[0] === 'add-user') {
  const password = await readPassword();
  const problem = checkNewAccount(args[1], password);
  if (problem) fail(problem);
  if (!(await storage.createUser(args[1], password))) fail('This username is already taken');
  console.log(`Created ${args[1]}`);
} else if (args.length === 2 && args[0] === 'set-password') {
  const password = await readPassword();
  const problem = checkNewAccount(args[1], password);
  if (problem) fail(problem);
  if (!(await storage.setPassword(args[1], password))) fail(`There is no user ${args[1]}`);
  console.log(`Changed the password of ${args[1]}`);
} else if (args.length === 2 && args[0] === 'delete-user') {
  if (!storage.deleteUser(args[1])) fail(`There is no user ${args[1]}`);
  console.log(`Deleted ${args[1]}`);
} else {
  fail(USAGE);
}
