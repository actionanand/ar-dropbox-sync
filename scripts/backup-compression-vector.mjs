import { webcrypto } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { gzipSync, gunzipSync } from 'node:zlib';

const { subtle } = webcrypto;
const password = Buffer.from('Sól-सुरक्षित-🔒-backup');
const plaintext = Buffer.from('Native backup fixture: தமிழ் · संस्कृतम् · 🌿\n'.repeat(3));
const magic = Buffer.from('4152475a0d0a1a0a0101', 'hex');
const segment = 1024 * 1024;

function pack(data) {
  const header = Buffer.alloc(18);
  magic.copy(header);
  header.writeBigUInt64BE(BigInt(data.length), 10);
  const gzip = gzipSync(data);
  // Canonicalize the fixture's OS field; native readers accept all OS values.
  gzip[9] = 255;
  return Buffer.concat([header, gzip]);
}

function unpack(frame) {
  if (!frame.subarray(0, 10).equals(magic)) throw Error('Unexpected ARGZ header');
  const decoded = gunzipSync(frame.subarray(18));
  if (BigInt(decoded.length) !== frame.readBigUInt64BE(10)) throw Error('Length mismatch');
  return decoded;
}

async function records(header, data, mode) {
  if (header.subarray(0, 9).toString('hex') !== '415244530d0a1a0a03' ||
      header.readUInt32BE(9) !== 600000) throw Error('Unexpected ARDS header');
  const base = await subtle.importKey('raw', password, 'PBKDF2', false, ['deriveKey']);
  const key = await subtle.deriveKey({ name: 'PBKDF2', hash: 'SHA-256', iterations: 600000,
    salt: Buffer.concat([Buffer.from('ARDS-v3'), header.subarray(13, 29)]) },
  base, { name: 'AES-GCM', length: 256 }, false, [mode]);
  const result = [];
  let offset = 0;
  let remaining = Number(header.readBigUInt64BE(37));
  const count = Math.ceil(remaining / segment);
  if (!Number.isSafeInteger(remaining) || remaining < 0 || count > 0xffffffff) throw Error('Invalid length');
  for (let index = 0; index <= count; index++) {
    const iv = Buffer.alloc(12);
    header.copy(iv, 0, 29, 37);
    iv.writeUInt32BE(index, 8);
    const length = Math.min(segment, remaining);
    const size = length + (mode === 'decrypt' ? 16 : 0);
    const algorithm = { name: 'AES-GCM', iv, additionalData: header, tagLength: 128 };
    result.push(Buffer.from(await subtle[mode](algorithm, key, data.subarray(offset, offset + size))));
    offset += size;
    remaining -= length;
  }
  if (offset !== data.length) throw Error('Unexpected record extent');
  return Buffer.concat(result);
}

if (process.argv[2]) {
  const envelope = readFileSync(process.argv[2]);
  const frame = await records(envelope.subarray(0, 45), envelope.subarray(45), 'decrypt');
  if (!unpack(frame).equals(plaintext)) throw Error('Unexpected native plaintext');
  console.log('Node WebCrypto decoded the native fixture');
} else {
  const frame = pack(plaintext);
  const header = Buffer.from('415244530d0a1a0a03000927c0000102030405060708090a0b0c0d0e0f10111213141516170000000000000000', 'hex');
  header.writeBigUInt64BE(BigInt(frame.length), 37);
  const encrypted = await records(header, frame, 'encrypt');
  const decoded = unpack(await records(header, encrypted, 'decrypt'));
  if (!decoded.equals(plaintext)) throw Error('Independent vector did not round trip');
  for (const [name, bytes] of Object.entries({ passwordUtf8: password, plaintext, frame,
    envelope: Buffer.concat([header, encrypted]) })) console.log(`${name}=${bytes.toString('hex')}`);
}
