// Helpers for the free server-side video converter (runs on GitHub Actions, no dependencies).
import { spawn, execFileSync } from 'node:child_process';
import fs from 'node:fs';

export function probe(path) {
  const out = execFileSync('ffprobe', ['-v', 'error', '-print_format', 'json', '-show_streams', '-show_format', path], { maxBuffer: 64 * 1024 * 1024 });
  const j = JSON.parse(out.toString());
  const v = (j.streams || []).find(s => s.codec_type === 'video') || null;
  const a = (j.streams || []).find(s => s.codec_type === 'audio') || null;
  const dur = parseFloat((j.format && j.format.duration) || (v && v.duration) || 0) || 0;
  const size = parseInt((j.format && j.format.size) || 0, 10) || (fs.existsSync(path) ? fs.statSync(path).size : 0);
  return {
    dur, size,
    vcodec: v ? v.codec_name : null, pix: v ? v.pix_fmt : null, w: v ? v.width : 0, h: v ? v.height : 0,
    rotated: !!(v && v.side_data_list && v.side_data_list.some(x => x.rotation)),
    acodec: a ? a.codec_name : null,
    bps: dur > 0 ? (size * 8) / dur : 0,
  };
}

// true when the "moov" box (the index) comes before the "mdat" box (the data): the file can start playing at once
export function moovFirst(path) {
  const fd = fs.openSync(path, 'r');
  try {
    const total = fs.fstatSync(fd).size; let off = 0; const hdr = Buffer.alloc(16);
    for (let i = 0; i < 64 && off + 8 <= total; i++) {
      fs.readSync(fd, hdr, 0, 16, off);
      let size = hdr.readUInt32BE(0); const type = hdr.toString('latin1', 4, 8);
      if (size === 1) size = Number(hdr.readBigUInt64BE(8));
      if (size === 0) size = total - off;
      if (type === 'moov') return true;
      if (type === 'mdat') return false;
      if (size < 8) return false;
      off += size;
    }
    return false;
  } finally { fs.closeSync(fd); }
}

// the video bit rate we aim for: about 100 MB for a long video (MAX COMPRESSION), never silly low or high
export function targetBps(info, kind) {
  if (kind === 'short') return 900000;
  const aim = info.dur > 0 ? (100 * 1048576 * 8) / info.dur : 1500000;
  return Math.round(Math.min(1500000, Math.max(450000, aim)));
}

// MAX COMPRESSION: every video is converted again. The caller keeps the new file only when it is smaller than the original
// (or when the original could not be played everywhere) and otherwise stores the reason in the video document.
export function decide(info, kind, moovAtStart) {
  const why = [];
  if (!info.vcodec) return { needs: false, why: ['no video stream'] };
  if (info.vcodec !== 'h264') why.push('codec ' + info.vcodec);
  if (info.pix && info.pix !== 'yuv420p') why.push('pixel format ' + info.pix);
  if (info.acodec && info.acodec !== 'aac') why.push('audio ' + info.acodec);
  if (!moovAtStart) why.push('index at the end');
  if (Math.max(info.w, info.h) > 1290) why.push('bigger than 720p');
  if (info.bps > targetBps(info, kind)) why.push('bit rate too high');
  if (!why.length) why.push('max compression');
  return { needs: true, why, mustConvert: why.some(w => w !== 'max compression' && w !== 'bit rate too high' && w !== 'bigger than 720p') };
}

export function transcode(inPath, outPath, info, kind, log = console.log) {
  const vb = targetBps(info, kind);
  const scale = "scale=w='if(gt(iw,ih),min(1280,iw),min(720,iw))':h=-2";
  const args = ['-hide_banner', '-nostdin', '-y', '-i', inPath, '-map', '0:v:0', '-map', '0:a:0?',
    '-vf', scale, '-c:v', 'libx264', '-preset', 'slow', '-profile:v', 'high', '-pix_fmt', 'yuv420p',
    '-crf', '29', '-maxrate', String(vb), '-bufsize', String(vb * 2),
    '-c:a', 'aac', '-b:a', '64k', '-ac', '2', '-movflags', '+faststart', '-progress', 'pipe:1', '-loglevel', 'error', outPath];
  return new Promise((resolve, reject) => {
    const p = spawn('ffmpeg', args, { stdio: ['ignore', 'pipe', 'inherit'] });
    let last = 0, buf = '';
    p.stdout.on('data', d => {
      buf += d.toString(); const lines = buf.split('\n'); buf = lines.pop();
      for (const l of lines) {
        const m = /^out_time_ms=(\d+)/.exec(l);
        if (m && info.dur > 0) { const pct = Math.min(99, Math.round((+m[1] / 1e6) / info.dur * 100)); if (pct >= last + 10) { last = pct; log('  converting ' + pct + '%'); } }
      }
    });
    p.on('error', reject);
    p.on('close', code => code === 0 ? resolve() : reject(new Error('ffmpeg exited with code ' + code)));
  });
}
