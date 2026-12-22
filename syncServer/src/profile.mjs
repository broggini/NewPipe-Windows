// SPDX-License-Identifier: GPL-3.0-or-later
// Reads request bodies the way syncCore's SyncJson does (ignoreUnknownKeys, explicitNulls = false,
// encodeDefaults): unknown keys are dropped, missing optional fields get their defaults and nulls are
// left out. Anything else that does not fit the model is a bad request.

export class InvalidRequest extends Error {}

const fail = () => { throw new InvalidRequest('The request is not valid'); };

const isObject = (value) => value !== null && typeof value === 'object' && !Array.isArray(value);

function int(value, { optional = false, fallback } = {}) {
  if (value === undefined || value === null) {
    if (optional) return fallback;
    fail();
  }
  if (typeof value !== 'number' || !Number.isSafeInteger(value)) fail();
  return value;
}

function str(value, { optional = false, fallback } = {}) {
  if (value === undefined || value === null) {
    if (optional) return fallback;
    fail();
  }
  if (typeof value !== 'string') fail();
  return value;
}

function list(value, read) {
  if (value === undefined || value === null) return [];
  if (!Array.isArray(value)) fail();
  return value.map((item) => {
    if (!isObject(item)) fail();
    return read(item);
  });
}

/** Drops keys whose value is undefined, like explicitNulls = false drops nulls. */
function compact(object) {
  for (const key of Object.keys(object)) if (object[key] === undefined) delete object[key];
  return object;
}

const subscription = (s) => compact({
  serviceId: int(s.serviceId),
  url: str(s.url),
  name: str(s.name, { optional: true, fallback: '' }),
  avatarUrl: str(s.avatarUrl, { optional: true }),
});

const remotePlaylist = (p) => compact({
  serviceId: int(p.serviceId),
  url: str(p.url),
  name: str(p.name, { optional: true, fallback: '' }),
  thumbnailUrl: str(p.thumbnailUrl, { optional: true }),
  uploader: str(p.uploader, { optional: true }),
  streamCount: int(p.streamCount, { optional: true }),
});

const stream = (s) => compact({
  serviceId: int(s.serviceId),
  url: str(s.url),
  title: str(s.title, { optional: true, fallback: '' }),
  streamType: str(s.streamType, { optional: true, fallback: 'VIDEO_STREAM' }),
  duration: int(s.duration, { optional: true, fallback: -1 }),
  uploader: str(s.uploader, { optional: true, fallback: '' }),
  uploaderUrl: str(s.uploaderUrl, { optional: true }),
  thumbnailUrl: str(s.thumbnailUrl, { optional: true }),
  uploadDate: int(s.uploadDate, { optional: true }),
});

const localPlaylist = (p) => ({
  id: str(p.id),
  name: str(p.name),
  streams: list(p.streams, stream),
});

export const CURRENT_SCHEMA = 1;

export function readProfile(p) {
  if (!isObject(p)) fail();
  return {
    schema: int(p.schema, { optional: true, fallback: CURRENT_SCHEMA }),
    subscriptions: list(p.subscriptions, subscription),
    remotePlaylists: list(p.remotePlaylists, remotePlaylist),
    localPlaylists: list(p.localPlaylists, localPlaylist),
  };
}

export const emptyProfile = () => readProfile({});

export function readCredentials(body) {
  if (!isObject(body)) fail();
  return {
    username: str(body.username),
    password: str(body.password),
    device: str(body.device, { optional: true, fallback: '' }),
  };
}

export function readUpload(body) {
  if (!isObject(body)) fail();
  return {
    baseRevision: int(body.baseRevision),
    device: str(body.device),
    profile: readProfile(body.profile),
  };
}

export function readRestore(body) {
  if (!isObject(body)) fail();
  return {
    revision: int(body.revision),
    device: str(body.device, { optional: true, fallback: '' }),
  };
}
