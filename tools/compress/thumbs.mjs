// Makes the missing thumbnails of videos on GitHub Actions. The uploader's browser tries to cut a frame,
// but when it cannot (codec it cannot play, slow phone, bad network) the video is saved without a picture.
// A thumbnail that is already there (including one the person chose) is never touched.
import admin from 'firebase-admin';
import { execFileSync, execSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const CLOUD = process.env.CLD_CLOUD_NAME || 'rct4qeol';
const PRESET = process.env.CLD_UPLOAD_PRESET || 'arain_unsigned';   // the same public preset the website uploads with
const MAX_MS = 20 * 60 * 1000;
const started = Date.now();

if (!process.env.FIREBASE_SERVICE_ACCOUNT) { console.error('Missing secret: FIREBASE_SERVICE_ACCOUNT'); process.exit(1); }
admin.initializeApp({ credential: admin.credential.cert(JSON.parse(process.env.FIREBASE_SERVICE_ACCOUNT)) });
const db = admin.firestore();

const snap = await db.collection('videos').select('thumbURL', 'videoURL', 'dur', 'title', 'status', 'channelId').get();
const todo = snap.docs.filter(d => { const v = d.data(); return !v.thumbURL && /^https:\/\//.test(v.videoURL || '') && v.status !== 'rejected'; });
console.log(`${snap.size} videos, ${todo.length} without a thumbnail`);
if (!todo.length) process.exit(0);

execSync('which ffmpeg || (sudo apt-get update -qq && sudo apt-get install -y -qq ffmpeg)', { stdio: 'inherit', shell: '/bin/bash' });

// reads only the part of the video it needs (the storage has a daily download cap)
function grab(url, at, out) {
  try {
    execFileSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y', '-ss', String(at), '-i', url, '-an', '-frames:v', '1',
      '-vf', "scale='min(540,iw)':-2", '-q:v', '4', out], { timeout: 120000, stdio: ['ignore', 'ignore', 'inherit'] });
    return fs.existsSync(out) && fs.statSync(out).size > 0;
  } catch (e) { return false; }
}
// average brightness 0..255
function light(file) {
  const px = execFileSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-i', file, '-vf', 'scale=32:32,format=gray', '-f', 'rawvideo', '-']);
  return px.reduce((a, b) => a + b, 0) / (px.length || 1);
}

let done = 0, failed = 0;
for (const doc of todo) {
  if (Date.now() - started > MAX_MS) { console.log('Time is up, the rest waits for the next run.'); break; }
  const v = doc.data(), dir = fs.mkdtempSync(path.join(os.tmpdir(), 'gzt-'));
  console.log(`\n== ${doc.id} "${v.title || ''}"`);
  try {
    // try a few moments and skip black intro frames
    const dur = Number(v.dur) || 0;
    const times = dur > 5 ? [dur * 0.1, dur * 0.3, dur * 0.55, 1] : [1, 0];
    let best = null, bestL = -1;
    for (let i = 0; i < times.length && bestL < 25; i++) {
      const out = path.join(dir, `f${i}.jpg`);
      if (!grab(v.videoURL, times[i].toFixed(2), out)) continue;
      const l = light(out);
      if (l > bestL) { best = out; bestL = l; }
    }
    if (!best) throw new Error('no picture could be read from the video');
    const fd = new FormData();
    fd.append('upload_preset', PRESET);
    fd.append('file', await fs.openAsBlob(best, { type: 'image/jpeg' }), `thumb_${v.channelId || 'x'}_${Date.now()}.jpg`);
    const r = await fetch(`https://api.cloudinary.com/v1_1/${CLOUD}/image/upload`, { method: 'POST', body: fd });
    const j = await r.json().catch(() => ({}));
    if (!r.ok || !j.secure_url) throw new Error('picture upload: ' + ((j.error && j.error.message) || r.status));
    const saved = await db.runTransaction(async tx => {
      const now = await tx.get(doc.ref);
      if (!now.exists || now.data().thumbURL) return false;   // deleted, or a picture was set meanwhile
      tx.update(doc.ref, { thumbURL: j.secure_url });
      return true;
    });
    console.log(saved ? '  thumbnail added' : '  skipped (changed meanwhile)');
    if (saved) done++;
  } catch (e) {
    console.error('  FAILED:', e && e.message);
    failed++;
  } finally {
    try { fs.rmSync(dir, { recursive: true, force: true }); } catch (e) { /* ignore */ }
  }
}
console.log(`\nFinished: ${done} thumbnails added, ${failed} failed.`);
process.exit(failed && !done ? 1 : 0);
