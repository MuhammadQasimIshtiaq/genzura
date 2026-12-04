// Free server-side video converter. Runs on GitHub Actions (see .github/workflows/compress.yml).
// It finds approved long videos on Backblaze B2, converts them to a small mp4 that every phone can play,
// uploads the new file, points the video to it and deletes the big original.
import admin from 'firebase-admin';
import { S3Client, GetObjectCommand, DeleteObjectCommand } from '@aws-sdk/client-s3';
import { getSignedUrl } from '@aws-sdk/s3-request-presigner';
import { Upload } from '@aws-sdk/lib-storage';
import { execSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import { pipeline } from 'node:stream/promises';
import { probe, moovFirst, decide, transcode } from './lib.mjs';
import { mustMatch } from './check.mjs';

const BUCKET = process.env.B2_BUCKET || 'gupzyvideos';
const ENDPOINT = process.env.B2_ENDPOINT || 'https://s3.eu-central-003.backblazeb2.com';
const REGION = (/s3\.([^.]+)\./.exec(ENDPOINT) || [])[1] || 'eu-central-003';
const PUBLIC_BASE = process.env.VIDEO_BASE || 'https://arain-api.muhammadqasimishtiaq0604.workers.dev/v/';
const MAX_MS = 5 * 3600 * 1000;           // stop starting new videos after 5 hours
const LOCK_MS = 4 * 3600 * 1000;          // someone else (the admin app) is working on it
const started = Date.now();

for (const k of ['FIREBASE_SERVICE_ACCOUNT', 'B2_KEY_ID', 'B2_APP_KEY']) {
  if (!process.env[k]) { console.error('Missing secret: ' + k); process.exit(1); }
}
admin.initializeApp({ credential: admin.credential.cert(JSON.parse(process.env.FIREBASE_SERVICE_ACCOUNT)) });
const db = admin.firestore();
const FV = admin.firestore.FieldValue;
const s3 = new S3Client({
  region: REGION, endpoint: ENDPOINT, forcePathStyle: true,
  credentials: { accessKeyId: String(process.env.B2_KEY_ID).replace(/\s+/g, ''), secretAccessKey: String(process.env.B2_APP_KEY).replace(/\s+/g, '') },   /* a pasted secret often carries a hidden space or new line */
  requestChecksumCalculation: 'WHEN_REQUIRED', responseChecksumValidation: 'WHEN_REQUIRED',
});

const keyOf = url => { const i = String(url || '').indexOf('/v/'); return i < 0 ? null : decodeURIComponent(String(url).slice(i + 3).split('?')[0]); };

const snap = await db.collection('videos').where('provider', '==', 'b2').get();
const todo = snap.docs
  .filter(d => { const v = d.data(); return v.videoURL && keyOf(v.videoURL) && !v.transcoded && (!v.status || v.status === 'approved') && !(v.transcodeLock && Date.now() - Number(v.transcodeLock) < LOCK_MS); })
  .sort((a, b) => (a.data().createdAt?.toMillis?.() || 0) - (b.data().createdAt?.toMillis?.() || 0));
console.log(`${snap.size} videos on B2, ${todo.length} to check`);
if (!todo.length) process.exit(0);

try { execSync('which ffmpeg || (sudo apt-get update -qq && sudo apt-get install -y -qq ffmpeg)', { stdio: 'inherit', shell: '/bin/bash' }); } catch (e) { console.error('ffmpeg is not available'); process.exit(1); }

let done = 0, kept = 0, failed = 0;
for (const doc of todo) {
  if (Date.now() - started > MAX_MS) { console.log('Time is up, the rest waits for the next run.'); break; }
  const v = doc.data(), oldKey = keyOf(v.videoURL), kind = v.kind === 'short' ? 'short' : 'long';
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'gz-'));
  const inP = path.join(dir, 'in'), outP = path.join(dir, 'out.mp4');
  console.log(`\n== ${doc.id} "${v.title || ''}" (${oldKey})`);
  try {
    await doc.ref.update({ transcodeLock: Date.now() });
    /* look at the file WITHOUT downloading all of it (B2 has a daily download cap): ffprobe reads only what it needs over the network */
    const link = await getSignedUrl(s3, new GetObjectCommand({ Bucket: BUCKET, Key: 'v/' + oldKey }), { expiresIn: 3600 });
    const head = await s3.send(new GetObjectCommand({ Bucket: BUCKET, Key: 'v/' + oldKey, Range: 'bytes=0-65535' }));
    await pipeline(head.Body, fs.createWriteStream(inP));
    const mf = moovFirst(inP), info = probe(link), d = decide(info, kind, mf);
    console.log(`  ${(info.size / 1048576).toFixed(0)} MB, ${Math.round(info.dur)} s, ${info.vcodec}/${info.acodec}, ${info.w}x${info.h}, ~${Math.round(info.bps / 1000)} kbps -> ${d.needs ? 'convert (' + d.why.join(', ') + ')' : 'not converted (' + d.why.join(', ') + ')'}`);
    const patch = { transcoded: true, transcodeLock: FV.delete(), forceTranscode: FV.delete() };
    if (!v.dur && info.dur) patch.dur = Math.round(info.dur);
    if (!d.needs) { await doc.ref.update({ ...patch, reviewCopy: false, compressNote: 'Not compressed: ' + d.why.join(', ') }); kept++; continue; }
    /* only a video that really needs converting is downloaded in full */
    const full = await s3.send(new GetObjectCommand({ Bucket: BUCKET, Key: 'v/' + oldKey }));
    await pipeline(full.Body, fs.createWriteStream(inP));
    await transcode(inP, outP, info, kind);
    const outSize = fs.statSync(outP).size;
    if (!outSize) throw new Error('empty output');
    /* the new file is not smaller and the original already plays everywhere: keep the original and say why */
    if (!d.mustConvert && outSize >= info.size) {
      const note = 'Not compressed: already well compressed (new copy ' + (outSize / 1048576).toFixed(1) + ' MB is not smaller than the original ' + (info.size / 1048576).toFixed(1) + ' MB)';
      console.log('  kept: ' + note);
      await doc.ref.update({ ...patch, reviewCopy: false, compressNote: note }); kept++; continue;
    }
    mustMatch(inP, outP);   /* never replace the original with a file whose picture is cut or stuck */
    const base = oldKey.replace(/\.[^./]+$/, '').replace(/-t$/, '');
    const newKey = base + '-t.mp4';
    await new Upload({ client: s3, queueSize: 3, partSize: 16 * 1048576, params: { Bucket: BUCKET, Key: 'v/' + newKey, Body: fs.createReadStream(outP), ContentType: 'video/mp4' } }).done();
    await doc.ref.update({ ...patch, videoURL: PUBLIC_BASE + newKey.split('/').map(encodeURIComponent).join('/'), reviewCopy: false, compressNote: 'Compressed ' + (info.size / 1048576).toFixed(1) + ' MB -> ' + (outSize / 1048576).toFixed(1) + ' MB' });
    if (newKey !== oldKey) { try { await s3.send(new DeleteObjectCommand({ Bucket: BUCKET, Key: 'v/' + oldKey })); } catch (e) { console.warn('  could not delete the original:', e.message); } }
    console.log(`  done: ${(info.size / 1048576).toFixed(0)} MB -> ${(outSize / 1048576).toFixed(0)} MB`);
    done++;
  } catch (e) {
    console.error('  FAILED:', e && e.message);
    failed++;
    try { await doc.ref.update({ transcodeLock: FV.delete() }); } catch (x) { /* ignore */ }
  } finally {
    try { fs.rmSync(dir, { recursive: true, force: true }); } catch (e) { /* ignore */ }
  }
}
console.log(`\nFinished: ${done} converted, ${kept} already fine, ${failed} failed.`);
process.exit(failed && !done && !kept ? 1 : 0);
