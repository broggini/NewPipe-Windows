// SPDX-License-Identifier: GPL-3.0-or-later
// Same tables as the earlier Kotlin server, so an existing sync.db can be used as it is.
import { mkdirSync } from 'node:fs';
import { dirname } from 'node:path';
import { DatabaseSync } from 'node:sqlite';
import { hashPassword, hashToken, newToken } from './passwords.mjs';
import { emptyProfile } from './profile.mjs';

const KEPT_REVISIONS = 50;

export class Storage {
  constructor(file, now = Date.now) {
    this.now = now;
    mkdirSync(dirname(file), { recursive: true });
    this.db = new DatabaseSync(file);
    this.db.exec(`
      PRAGMA journal_mode = WAL;
      PRAGMA synchronous = FULL;
      PRAGMA foreign_keys = ON;
      PRAGMA busy_timeout = 5000;
      CREATE TABLE IF NOT EXISTS users (
        id INTEGER PRIMARY KEY AUTOINCREMENT,
        name TEXT NOT NULL UNIQUE COLLATE NOCASE,
        password TEXT NOT NULL
      );
      CREATE TABLE IF NOT EXISTS tokens (
        hash TEXT PRIMARY KEY,
        user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        device TEXT NOT NULL,
        created_at INTEGER NOT NULL
      );
      CREATE TABLE IF NOT EXISTS revisions (
        user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
        revision INTEGER NOT NULL,
        created_at INTEGER NOT NULL,
        device TEXT NOT NULL,
        subscriptions INTEGER NOT NULL,
        playlists INTEGER NOT NULL,
        data TEXT NOT NULL,
        PRIMARY KEY (user_id, revision)
      );
    `);
  }

  close() { this.db.close(); }

  get(sql, ...args) { return this.db.prepare(sql).get(...args); }
  run(sql, ...args) { return this.db.prepare(sql).run(...args).changes; }

  hasUsers() { return this.get('SELECT 1 AS x FROM users LIMIT 1') !== undefined; }

  /**
   * @returns the user, or null if the name is taken, or if onlyIfFirst is set and there are users already.
   * The password is hashed first: everything after that runs without a pause, so nothing can come in between.
   */
  async createUser(name, password, onlyIfFirst = false) {
    const hash = await hashPassword(password);
    if (onlyIfFirst && this.hasUsers()) return null;
    const created = this.run('INSERT OR IGNORE INTO users (name, password) VALUES (?, ?)', name, hash);
    return created === 0 ? null : this.findUser(name).user;
  }

  /** @returns {{user: {id, name}, password: string} | null} */
  findUser(name) {
    const row = this.get('SELECT id, name, password FROM users WHERE name = ?', name);
    return row ? { user: { id: row.id, name: row.name }, password: row.password } : null;
  }

  /** Also signs out all devices. */
  async setPassword(name, password) {
    const hash = await hashPassword(password);
    const found = this.findUser(name);
    if (!found) return false;
    this.run('UPDATE users SET password = ? WHERE id = ?', hash, found.user.id);
    this.run('DELETE FROM tokens WHERE user_id = ?', found.user.id);
    return true;
  }

  deleteUser(name) { return this.run('DELETE FROM users WHERE name = ?', name) > 0; }

  createToken(user, device) {
    const token = newToken();
    this.run('INSERT INTO tokens (hash, user_id, device, created_at) VALUES (?, ?, ?, ?)',
      hashToken(token), user.id, device, this.now());
    return token;
  }

  userOfToken(token) {
    const row = this.get('SELECT u.id, u.name FROM tokens t JOIN users u ON u.id = t.user_id WHERE t.hash = ?',
      hashToken(token));
    return row ? { id: row.id, name: row.name } : null;
  }

  deleteToken(token) { this.run('DELETE FROM tokens WHERE hash = ?', hashToken(token)); }

  currentRevision(user) {
    return this.get('SELECT MAX(revision) AS r FROM revisions WHERE user_id = ?', user.id)?.r ?? 0;
  }

  /** The data column is stored already normalised, it is sent back as it is. */
  profileJson(user) {
    const revision = this.currentRevision(user);
    const row = this.get('SELECT data FROM revisions WHERE user_id = ? AND revision = ?', user.id, revision);
    return row
      ? `{"revision":${revision},"profile":${row.data}}`
      : JSON.stringify({ revision: 0, profile: emptyProfile() });
  }

  /** @returns the new revision, or null if baseRevision is not the current revision */
  save(user, baseRevision, device, profile) {
    return this.saveJson(user, baseRevision, device, JSON.stringify(profile),
      profile.subscriptions.length, profile.localPlaylists.length + profile.remotePlaylists.length);
  }

  saveJson(user, baseRevision, device, data, subscriptions, playlists) {
    if (this.currentRevision(user) !== baseRevision) return null;
    const info = { revision: baseRevision + 1, createdAt: this.now(), device, subscriptions, playlists };
    this.run(`INSERT INTO revisions (user_id, revision, created_at, device, subscriptions, playlists, data)
      VALUES (?, ?, ?, ?, ?, ?, ?)`,
    user.id, info.revision, info.createdAt, info.device, info.subscriptions, info.playlists, data);
    this.run('DELETE FROM revisions WHERE user_id = ? AND revision <= ?', user.id, info.revision - KEPT_REVISIONS);
    return info;
  }

  history(user) {
    return this.db.prepare(`SELECT revision, created_at AS createdAt, device, subscriptions, playlists
      FROM revisions WHERE user_id = ? ORDER BY revision DESC`).all(user.id).map((row) => ({ ...row }));
  }

  /** Saves an old revision as the newest one, so that a restore can be undone as well. */
  restore(user, revision, device) {
    const row = this.get('SELECT data, subscriptions, playlists FROM revisions WHERE user_id = ? AND revision = ?',
      user.id, revision);
    if (!row) return null;
    return this.saveJson(user, this.currentRevision(user), device, row.data, row.subscriptions, row.playlists);
  }
}
