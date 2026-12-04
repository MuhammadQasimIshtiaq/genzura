// Converts big / hard-to-play Cloudinary videos (the shorts) on GitHub Actions, the same way run.mjs does for Backblaze.
// The original is deleted only after the new file is checked, uploaded and saved on the video.
import admin from 'firebase-admin';
import crypto from 'node:crypto';
import { execSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { Readable } from 'node:stream';
import { pipeline } from 'node:stream/promises';
import { probe, decide, transcode } from './lib.mjs';
import { mustMatch } from './check.mjs';

const CLOUD = process.env.CLD_CLOUD_NAME || 'rct4qeol';
const KEY = String(process.env.CLD_API_KEY || '').replace(/\s+/g, ''), SECRET = String(process.env.CLD_API_SECRET || '').replace(/\s+/g, '');
const LOCK_MS = 4 * 3600 * 1000, MAX_MS = 3600 * 1000;
const started = Date.now();

if (!KEY || !SECRET) { console.log('Cloudinary videos skipped: add the secrets CLD_API_KEY and CLD_API_SECRET. The originals stay as they are.'); process.exit(0); }
if (!process.env.FIREBASE_SERVICE_ACCOUNT) { console.error('Missing secret: FIREBASE_SERVICE_ACCOUNT'); process.exit(1); }
admin.initializeApp({ credential: admin.credential.cert(JSON.parse(process.env.FIREBASE_SERVICE_ACCOUNT)) });
const db = admin.firestore(), FV = admin.firestore.FieldValue;

const idOf = url => { const m = String(url || '').match(/^https:\/\/res\.cloudinary\.com\/([^/]+)\/video\/upload\/(?:[^/]*\/)*?(?:v\d+\/)?([^/]+?)(?:\.[A-Za-z0-9]{2,5})?(?:\?.*)?$/); return m && m[1] === CLOUD ? decodeURIComponent(m[2]) : null; };
async function api(action, params, file) {
  const p = { ...params, timestamp: String(Math.floor(Date.now() / 1000)) };
  const signature = crypto.createHash('sha1').update(Object.keys(p).sort().map(k => k + '=' + p[k]).join('&') + SECRET).digest('hex');
  const fd = new FormData();
  Object.entries({ ...p, api_key: KEY, signature }).forEach(([k, v]) => fd.append(k, v));
  if (file) fd.append('file', await fs.openAsBlob(file, { type: 'video/mp4' }), 'video.mp4');
  const r = await fetch(`https://api.cloudinary.com/v1_1/${CLOUD}/video/${action}`, { method: 'POST', body: fd });
  const j = await r.json().catch(() => ({}));
  if (!r.ok) throw new Error('Cloudinary ' + action + ': ' + ((j.error && j.error.message) || r.status));
  return j;
}

const snap = await db.collection('videos').where('reviewCopy', '==', true).get();
const todo = snap.docs.filter(d => { const v = d.data(); return v.provider !== 'b2' && idOf(v.videoURL) && (!v.status || v.status === 'approved') && !(v.transcodeLock && Date.now() - Number(v.transcodeLock) < LOCK_MS); });
console.log(`${todo.length} Cloudinary videos to check`);
if (!todo.length) process.exit(0);
execSync('which ffmpeg || (sudo apt-get update -qq && sudo apt-get install -y -qq ffmpeg)', { stdio: 'inherit', shell: '/bin/bash' });

let done = 0, kept = 0, failed = 0;
for (const doc of todo) {
  if (Date.now() - started > MAX_MS) { console.log('Time is up, the rest waits for the next run.'); break; }
  const v = doc.data(), orig = v.videoURL, oldId = idOf(orig), kind = v.kind === 'short' ? 'short' : 'long';
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'gz-')), inP = path.join(dir, 'in'), outP = path.join(dir, 'out.mp4');
  console.log(`\n== ${doc.id} "${v.title || ''}"`);
  let newId = null, saved = false;
  try {
    await doc.ref.update({ transcodeLock: Date.now() });
    const r = await fetch(orig);
    if (!r.ok) throw new Error('could not download the original (' + r.status + ')');
    await pipeline(Readable.fromWeb(r.body), fs.createWriteStream(inP));
    const info = probe(inP), d = decide(info, kind, true);
    const mustConvert = !!v.forceTranscode || !!d.mustConvert;
    const keep = async why => { await doc.ref.update({ reviewCopy: false, transcodeLock: FV.delete(), forceTranscode: FV.delete(), compressNote: 'Not compressed: ' + why }); console.log('  kept: ' + why); kept++; };
    if (!info.vcodec || (!d.needs && !mustConvert)) { await keep(info.vcodec ? d.why.join(', ') : 'no video stream'); continue; }
    await transcode(inP, outP, info, kind);
    mustMatch(inP, outP);
    const outSize = fs.statSync(outP).size;
    if (!mustConvert && outSize >= info.size) { await keep('already well compressed (new copy ' + (outSize / 1048576).toFixed(1) + ' MB is not smaller than the original ' + (info.size / 1048576).toFixed(1) + ' MB)'); continue; }
    newId = `video_${v.channelId}_${Date.now()}c`;
    const up = await api('upload', { public_id: newId }, outP);
    newId = up.public_id;
    const patch = { videoURL: up.secure_url, reviewCopy: false, compressNote: 'Compressed ' + (info.size / 1048576).toFixed(1) + ' MB -> ' + (outSize / 1048576).toFixed(1) + ' MB', transcodeLock: FV.delete(), forceTranscode: FV.delete() };
    /* a thumbnail made from the old file must move to the new one; a picture the person chose stays */
    if (!v.thumbURL || v.thumbURL.includes(oldId)) patch.thumbURL = up.secure_url.replace('/video/upload/', '/video/upload/so_1,f_jpg,q_auto,w_540/').replace(/\.[a-z0-9]+$/i, '.jpg');
    await db.runTransaction(async tx => {
      const now = await tx.get(doc.ref);
      if (!now.exists || now.data().videoURL !== orig) throw new Error('the video was changed or deleted meanwhile');
      tx.update(doc.ref, patch);
    });
    saved = true; done++;
    console.log(`  done: ${(info.size / 1048576).toFixed(0)} MB -> ${(outSize / 1048576).toFixed(0)} MB`);
    try { await api('destroy', { public_id: oldId }); } catch (e) { console.warn('  could not delete the original:', e.message); }
  } catch (e) {
    console.error('  FAILED:', e && e.message);
    failed++;
    if (newId && !saved) { try { await api('destroy', { public_id: newId }); } catch (x) { /* ignore */ } }
    try { await doc.ref.update({ transcodeLock: FV.delete() }); } catch (x) { /* ignore */ }
  } finally {
    try { fs.rmSync(dir, { recursive: true, force: true }); } catch (e) { /* ignore */ }
  }
}
console.log(`\nFinished: ${done} converted, ${kept} kept, ${failed} failed.`);
process.exit(failed && !done && !kept ? 1 : 0);
