import { webcrypto } from 'node:crypto';

const { subtle } = webcrypto;
const utf8 = new TextEncoder();
const plaintext = utf8.encode('AR Dropbox Sync 🔒\n');
const password = utf8.encode('Sól-सुरक्षित-🔒-backup');
const header = Buffer.alloc(45);
Buffer.from('415244530d0a1a0a02', 'hex').copy(header);
header.writeUInt32BE(600000, 9);
Buffer.from('000102030405060708090a0b0c0d0e0f', 'hex').copy(header, 13);
Buffer.from('1011121314151617', 'hex').copy(header, 29);
header.writeBigUInt64BE(BigInt(plaintext.length), 37);
const base = await subtle.importKey('raw', password, 'PBKDF2', false, ['deriveKey']);
const key = await subtle.deriveKey({ name: 'PBKDF2', hash: 'SHA-256', iterations: 600000,
  salt: Buffer.concat([utf8.encode('ARDS-v2'), header.subarray(13, 29)]) },
base, { name: 'AES-GCM', length: 256 }, false, ['encrypt', 'decrypt']);

const records = [];
for (const [index, clear] of [plaintext, new Uint8Array()].entries()) {
  const iv = Buffer.alloc(12);
  header.copy(iv, 0, 29, 37);
  iv.writeUInt32BE(index, 8);
  const algorithm = { name: 'AES-GCM', iv, additionalData: header, tagLength: 128 };
  const encrypted = await subtle.encrypt(algorithm, key, clear);
  const decoded = await subtle.decrypt(algorithm, key, encrypted);
  if (!Buffer.from(decoded).equals(clear)) throw new Error('Vector did not round trip');
  records.push(Buffer.from(encrypted));
}
console.log(Buffer.concat([header, ...records]).toString('hex'));
