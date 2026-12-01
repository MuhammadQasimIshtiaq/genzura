// Is the converted file complete? Reads the time of every picture frame, so a picture that stops early is caught.
import { execFileSync } from 'node:child_process';

export function picture(path) {
  const out = execFileSync('ffprobe', ['-v', 'error', '-select_streams', 'v:0', '-show_entries', 'packet=pts_time', '-of', 'csv=p=0', path], { maxBuffer: 64 * 1024 * 1024 });
  const t = out.toString().split('\n').map(x => parseFloat(x)).filter(Number.isFinite).sort((a, b) => a - b);
  let gap = 0;
  for (let i = 1; i < t.length; i++) gap = Math.max(gap, t[i] - t[i - 1]);
  return { frames: t.length, start: t[0] || 0, end: t.length ? t[t.length - 1] : 0, gap };
}

// throws when the new file lost picture compared with the original
export function mustMatch(inPath, outPath) {
  const a = picture(inPath), b = picture(outPath), len = a.end - a.start;
  if (!b.frames) throw new Error('the new file has no picture');
  if ((b.end - b.start) < len - Math.max(1, len * 0.03)) throw new Error(`the new picture is shorter (${(b.end - b.start).toFixed(1)} s of ${len.toFixed(1)} s)`);
  if (b.gap > Math.max(1.5, a.gap + 0.5)) throw new Error(`the new picture has a ${b.gap.toFixed(1)} s gap`);
}
