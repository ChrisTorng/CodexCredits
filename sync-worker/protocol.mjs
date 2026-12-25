export const MAX_RECORDS = 100;
export const MAX_CIPHER = 4096;
export const MAX_SNAPSHOT = 65536;
export const MAX_BODY = 512 * 1024;
export const MAX_ROWS = 100_000;
export const LEASE_SECONDS = 300;
export const ACTION_GRACE_SECONDS = 120;

export class ProtocolError extends Error {
  constructor(code, status = 400) {
    super(code);
    this.code = code;
    this.status = status;
  }
}
const hex = v => typeof v === 'string' && /^[0-9a-f]{64}$/.test(v);
const integer = v => Number.isSafeInteger(v) && v >= 0;
const object = v => v !== null && typeof v === 'object' && !Array.isArray(v);
const cipher = (v, max) => typeof v === 'string' && v.length <= max && /^[A-Za-z0-9_-]+$/.test(v);
const valid = (condition, message) => {
  if (!condition) throw new ProtocolError(message);
};
function exactKeys(v, keys) {
  valid(Object.keys(v).every(k => keys.includes(k)), 'unknown_field');
}

export function parseRequest(path, v) {
  valid(object(v), 'invalid_object');
  valid(hex(v.room), 'invalid_room');
  valid(typeof v.device === 'string' && /^[A-Za-z0-9_-]{1,64}$/.test(v.device), 'invalid_device');
  valid(v.platform === 'desktop' || v.platform === 'mobile', 'invalid_platform');
  if (path === '/v1/exchange') {
    exactKeys(v, ['room','device','platform','after','records','snapshot']);
    valid(integer(v.after), 'invalid_cursor');
    valid(Array.isArray(v.records) && v.records.length <= MAX_RECORDS, 'invalid_records');
    for (const r of v.records) {
      valid(object(r), 'invalid_record');
      exactKeys(r, ['id','cipher']);
      valid(hex(r.id) && cipher(r.cipher, MAX_CIPHER), 'invalid_record');
    }
    if (v.snapshot !== undefined) {
      valid(object(v.snapshot), 'invalid_snapshot');
      exactKeys(v.snapshot, ['epoch','version','cipher']);
      valid(integer(v.snapshot.epoch) && integer(v.snapshot.version) && cipher(v.snapshot.cipher, MAX_SNAPSHOT), 'invalid_snapshot');
    }
  } else if (path === '/v1/action') {
    exactKeys(v, ['room','device','platform','op','id','kind','manual','status','proof']);
    valid(['begin','finish','resolve'].includes(v.op), 'invalid_operation');
    valid(hex(v.id) && ['five','banked'].includes(v.kind), 'invalid_action');
    valid(v.manual === undefined || typeof v.manual === 'boolean', 'invalid_manual');
    valid(v.proof === undefined || cipher(v.proof, MAX_CIPHER), 'invalid_proof');
    if (v.op === 'begin') {
      valid(v.status === undefined, 'invalid_begin');
    } else {
      valid(v.manual === undefined, 'invalid_manual');
      valid(['confirmed','not_sent','uncertain'].includes(v.status), 'invalid_status');
      if (v.op === 'resolve') {
        valid(v.status !== 'uncertain' && !!v.proof, 'resolution_requires_proof');
      }
    }
  } else throw new ProtocolError('not_found', 404);
  return v;
}

// Both values are fixed-size lowercase hexadecimal; never log either one.
// Keep timing independent of the location of the first differing character.
export function authorized(header, secret) {
  if (!hex(secret) || typeof header !== 'string' || !header.startsWith('Bearer ')) return false;
  const supplied = header.slice(7);
  if (!hex(supplied)) return false;
  let difference = 0;
  for (let i = 0; i < 64; i++) difference |= supplied.charCodeAt(i) ^ secret.charCodeAt(i);
  return difference === 0;
}

export async function limitedJson(request) {
  const advertised = request.headers.get('content-length');
  if (advertised && Number(advertised) > MAX_BODY) throw new ProtocolError('body_too_large', 413);
  if (!request.body) throw new ProtocolError('invalid_json');
  const reader = request.body.getReader();
  const chunks = [];
  let size = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) break;
      size += value.length;
      if (size > MAX_BODY) {
        await reader.cancel();
        throw new ProtocolError('body_too_large', 413);
      }
      chunks.push(value);
    }
  } finally {
    reader.releaseLock();
  }
  const bytes = new Uint8Array(size);
  let i = 0;
  for (const chunk of chunks) { bytes.set(chunk, i); i += chunk.length; }
  try {
    return JSON.parse(new TextDecoder('utf-8', {fatal: true}).decode(bytes));
  } catch {
    throw new ProtocolError('invalid_json');
  }
}
