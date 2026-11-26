// Free server-side AI safety check (runs on GitHub Actions, same rules as the admin app's AI).
// Looks at pending videos and posts: picture frames (NSFW) + words/text (toxic). Safe -> approved, clearly explicit -> rejected,
// anything unsure stays pending for you with a note.
import admin from 'firebase-admin';
import { execSync, execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

if (!process.env.FIREBASE_SERVICE_ACCOUNT) { console.error('Missing secret: FIREBASE_SERVICE_ACCOUNT'); process.exit(1); }
admin.initializeApp({ credential: admin.credential.cert(JSON.parse(process.env.FIREBASE_SERVICE_ACCOUNT)) });
const db = admin.firestore(), FV = admin.firestore.FieldValue;

const BAD = ['madarchod','madrchod','behenchod','bhenchod','bhosdi','bhosda','chutiya','chutia','gandu','randi','haramzada','harami','kanjar','lund','gaand','wajib ul qatal','wajibul qatal','gustakh','maar do','kill yourself','nigger','faggot','fuck','bitch','whore','cunt','rape','مادرچود','بہن چود','حرامی','کنجر','رنڈی','گشتاخ','واجب القتل'];
const words = text => { const s = ' ' + String(text || '').toLowerCase().replace(/[^a-z؀-ۿ]+/g, ' ') + ' '; return BAD.filter(w => s.includes(' ' + w + ' ') || (w.length > 5 && s.includes(w))); };

const [vs, ps] = await Promise.all([db.collection('videos').where('status', '==', 'pending').get(), db.collection('posts').where('status', '==', 'pending').get()]);
const items = [
  ...vs.docs.map(d => ({ t: 'video', id: d.id, ref: d.ref, ...d.data() })),
  ...ps.docs.map(d => ({ t: 'post', id: d.id, ref: d.ref, ...d.data() })),
].filter(it => it.detailsDone !== false && !it.aiChecked);
console.log(`${vs.size + ps.size} pending, ${items.length} to check`);
if (!items.length) process.exit(0);

try { execSync('which ffmpeg || (sudo apt-get update -qq && sudo apt-get install -y -qq ffmpeg)', { stdio: 'inherit', shell: '/bin/bash' }); } catch (e) { console.warn('ffmpeg missing: only pictures from links will be checked'); }
execSync('npm install --no-save --no-audit --no-fund @huggingface/transformers@3.0.2', { stdio: 'inherit', cwd: path.dirname(new URL(import.meta.url).pathname) });
const T = await import('@huggingface/transformers');
T.env.allowLocalModels = false;
T.env.cacheDir = process.env.HF_CACHE || path.join(os.homedir(), '.cache', 'gz-hf');
let img = null, txt = null;
for (const m of ['AdamCodd/vit-base-nsfw-detector', 'Falconsai/nsfw_image_detection']) {
  try { img = await T.pipeline('image-classification', m, { dtype: 'q8' }); break; } catch (e1) { try { img = await T.pipeline('image-classification', m); break; } catch (e2) { console.warn('model failed', m, e2.message); } }
}
try { txt = await T.pipeline('text-classification', 'Xenova/toxic-bert', { dtype: 'q8' }); } catch (e) { console.warn('text model not loaded', e.message); }
if (!img) { console.error('Image AI could not load: everything stays manual.'); process.exit(0); }

const tmp = fs.mkdtempSync(path.join(os.tmpdir(), 'gz-ai-'));
const cldFrame = (u, t) => (u && u.includes('/video/upload/')) ? u.replace('/video/upload/', '/video/upload/so_' + t + ',w_384,f_jpg/').replace(/\.[a-z0-9]+(\?.*)?$/i, '.jpg') : null;
const cldImg = u => (u && u.includes('/image/upload/')) ? u.replace('/image/upload/', '/image/upload/w_384,f_jpg/') : u;
let n = 0;
function grab(url, dur) {                       // frames taken straight from a video link
  const out = [];
  for (const f of [0.1, 0.5, 0.9]) {
    const p = path.join(tmp, `f${++n}.jpg`);
    try { execFileSync('ffmpeg', ['-hide_banner', '-loglevel', 'error', '-y', '-ss', String(Math.max(0.1, (dur || 10) * f)), '-i', url, '-frames:v', '1', '-vf', 'scale=384:-2', p], { timeout: 120000 }); if (fs.existsSync(p)) out.push(p); } catch (e) { /* skip this frame */ }
  }
  return out;
}
function framesOf(it) {
  const out = [];
  if (it.t === 'video') {
    if (it.videoURL && it.videoURL.includes('/video/upload/')) ['10p', '50p', '90p'].forEach(t => { const f = cldFrame(it.videoURL, t); if (f) out.push(f); });
    else { if (it.thumbURL && it.thumbURL.startsWith('https://')) out.push(cldImg(it.thumbURL)); if (it.videoURL) out.push(...grab(it.videoURL, it.dur)); }
  } else (it.media || []).slice(0, 4).forEach(m => { if (m.type === 'video') { const f = cldFrame(m.url, '50p'); if (f) out.push(f); } else if (m.url) out.push(cldImg(m.url)); });
  return out;
}
async function check(it) {
  const urls = framesOf(it);
  if (!urls.length) return { verdict: 'manual', why: 'AI could not check the picture' };
  let max = 0, ok = 0;
  for (const u of urls) {
    try {
      const r = await img(u, { top_k: 5 });
      const s = r.filter(x => /nsfw|porn|explicit|hentai/i.test(x.label)).reduce((a, x) => a + x.score, 0);
      max = Math.max(max, s); ok++;
    } catch (e) { console.warn('  frame failed', e.message); }
  }
  const text = [it.title, it.desc, it.caption].filter(Boolean).join(' . ').slice(0, 500);
  const w = words(text);
  let tox = 0, toxOk = !text.trim();
  if (txt && text.trim()) { try { const r = await txt(text, { top_k: 6 }); [].concat(r).forEach(x => { if (/toxic|obscene|threat|insult|hate/i.test(x.label)) tox = Math.max(tox, x.score); }); toxOk = true; } catch (e) { /* text not checked */ } }
  const pct = Math.round(max * 100);
  if (ok >= Math.min(2, urls.length) && max >= 0.9) return { verdict: 'reject', nsfw: max, why: 'explicit picture (' + pct + '%)' };
  const why = [];
  if (ok < urls.length) why.push('some frames could not be checked');
  if (max > 0.05) why.push('picture ' + pct + '% NSFW');
  if (w.length) why.push('bad words: ' + w.slice(0, 3).join(', '));
  if (tox >= 0.5) why.push('text looks toxic');
  if (!toxOk) why.push('text not checked');
  if (!why.length) return { verdict: 'safe', nsfw: max, why: 'looks safe' };
  return { verdict: 'manual', nsfw: max, why: why.join(' · ') };
}

let ok = 0, rej = 0, man = 0;
for (const it of items) {
  console.log(`\n== ${it.t} ${it.id} "${(it.title || it.caption || '').slice(0, 60)}"`);
  let r; try { r = await check(it); } catch (e) { r = { verdict: 'manual', why: 'AI error' }; }
  console.log('  ->', r.verdict, r.why);
  try {
    const owner = it.t === 'video' ? it.channelId : it.uid;
    if (r.verdict === 'safe') { await it.ref.update({ status: 'approved', reviewedBy: 'ai', reviewedAt: FV.serverTimestamp(), aiNsfw: r.nsfw || 0, aiChecked: true }); ok++; }
    else if (r.verdict === 'reject') {
      await db.collection('moderationLog').add({ type: it.t, targetId: it.id, ownerUid: owner || null, channelName: it.channelName || '', title: (it.title || it.caption || '').slice(0, 200),
        mediaURL: it.t === 'video' ? (it.videoURL || '') : ((it.media && it.media[0] && it.media[0].url) || ''), thumbURL: it.thumbURL || '', uploadedAt: it.createdAt || null,
        decision: 'ai-reject', reason: 'AI: ' + r.why, reviewedBy: 'ai', reviewedAt: FV.serverTimestamp() });
      await it.ref.update({ status: 'rejected', rejectReason: 'AI: ' + r.why, reviewedBy: 'ai', aiRejected: true, aiNsfw: r.nsfw || 0, reviewedAt: FV.serverTimestamp(), aiChecked: true }); rej++;
    } else { await it.ref.update({ aiChecked: true, aiNote: String(r.why || '').slice(0, 200) }); man++; }
  } catch (e) { console.error('  could not save:', e.message); }
}
try { fs.rmSync(tmp, { recursive: true, force: true }); } catch (e) { /* ignore */ }
console.log(`\nAI check finished: ${ok} approved, ${rej} rejected, ${man} left for you.`);
