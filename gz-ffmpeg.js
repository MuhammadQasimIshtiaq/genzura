/* gz-ffmpeg.js — FFmpeg.wasm video compressor for Genzura.
   Runs inside a Web Worker (FFmpeg.wasm starts its own worker), so the page never freezes.
   Loaded lazily from jsDelivr (already allowed in the CSP) the first time a video is compressed,
   the browser keeps it cached afterwards. Used for 'upload' and 'long' videos by smartCompressVideo().
   Public API:
     window.gzFFmpegSupported()                       -> true/false
     window.gzFFmpegCompress(file, opts, onProgress)  -> Promise<Blob (video/mp4)>
       opts: { w, h, fps, videoBps, audioBps, timeout(ms), signal(AbortSignal) }
       onProgress(0..100)
   At most 2 videos are compressed at the same time (phone memory); the rest wait in a queue.
   Inside the Android app (window.AndroidCompress exists) the video is compressed natively by the phone's hardware encoder
   in a foreground service, so it keeps going when the app is in the background; FFmpeg.wasm is the fallback. */
(function(){
  'use strict';
  var V_FF = '0.12.10', V_CORE = '0.12.6';
  var BASE_FF = 'https://cdn.jsdelivr.net/npm/@ffmpeg/ffmpeg@' + V_FF + '/dist/umd/';
  var BASE_CORE = 'https://cdn.jsdelivr.net/npm/@ffmpeg/core@' + V_CORE + '/dist/esm/';   /* ESM core: FFmpeg's worker is a module worker */
  var MAX_PARALLEL = 2, MAX_INPUT_BYTES = 2 * 1024 * 1024 * 1024;
  var libP = null, workerP = null, running = 0, queue = [];

  function supported(){
    return typeof Worker !== 'undefined' && typeof WebAssembly === 'object' && typeof fetch === 'function' && typeof File === 'function';
  }
  function busy(d){ try{ if(d > 0){ if(window.gzBusyBegin) window.gzBusyBegin(); } else if(window.gzBusyEnd) window.gzBusyEnd(); }catch(e){} }

  function loadLib(){
    if(libP) return libP;
    libP = new Promise(function(res, rej){
      if(window.FFmpegWASM && window.FFmpegWASM.FFmpeg) return res();
      var s = document.createElement('script');
      s.src = BASE_FF + 'ffmpeg.js'; s.crossOrigin = 'anonymous';
      s.onload = function(){ (window.FFmpegWASM && window.FFmpegWASM.FFmpeg) ? res() : rej(new Error('FFmpeg did not load')); };
      s.onerror = function(){ rej(new Error('Could not download FFmpeg')); };
      document.head.appendChild(s);
    });
    libP.catch(function(){ libP = null; });
    return libP;
  }
  /* a worker cannot be started straight from another website, so FFmpeg's worker file is turned into a local blob: URL */
  function workerURL(){
    if(workerP) return workerP;
    workerP = fetch(BASE_FF + '814.ffmpeg.js').then(function(r){
      if(!r.ok) throw new Error('Could not download FFmpeg worker');
      return r.blob();
    }).then(function(b){ return URL.createObjectURL(new Blob([b], { type:'text/javascript' })); });
    workerP.catch(function(){ workerP = null; });
    return workerP;
  }

  function buildArgs(name, o){
    var vk = Math.max(150, Math.round((o.videoBps || 1500000) / 1000));
    var ak = Math.max(48, Math.round((o.audioBps || 96000) / 1000));
    var vf = 'scale=' + o.w + ':' + o.h + ':flags=bicubic';
    if(o.fps) vf += ',fps=' + o.fps;
    return ['-i', '/in/' + name, '-map', '0:v:0', '-map', '0:a:0?', '-vf', vf,
      '-c:v', 'libx264', '-preset', 'ultrafast', '-crf', '30', '-maxrate', vk + 'k', '-bufsize', (vk * 2) + 'k',
      '-pix_fmt', 'yuv420p', '-profile:v', 'main', '-c:a', 'aac', '-b:a', ak + 'k', '-ac', '2',
      '-movflags', '+faststart', '-y', 'out.mp4'];
  }

  async function runJob(j){
    var ff = null, o = j.opts;
    busy(1);
    try{
      if(!o.w || !o.h) throw new Error('missing target size');
      if(j.file.size > MAX_INPUT_BYTES) throw new Error('video too large for browser compression');
      if(o.signal && o.signal.aborted) throw new Error('cancelled');
      await loadLib();
      var wurl = await workerURL();
      ff = new window.FFmpegWASM.FFmpeg();
      ff.on('progress', function(e){
        var p = Math.round(Math.max(0, Math.min(1, e && isFinite(e.progress) ? e.progress : 0)) * 100);
        try{ if(j.onProgress) j.onProgress(p); }catch(x){}
      });
      if(o.signal) o.signal.addEventListener('abort', function(){ try{ ff.terminate(); }catch(x){} });
      await ff.load({ classWorkerURL: wurl, coreURL: BASE_CORE + 'ffmpeg-core.js', wasmURL: BASE_CORE + 'ffmpeg-core.wasm' });
      var m = /\.([a-z0-9]{1,5})$/i.exec(j.file.name || ''), name = 'input.' + (m ? m[1].toLowerCase() : 'mp4');
      await ff.createDir('/in');
      /* WORKERFS reads the file straight from disk: no second copy of a big video in memory */
      await ff.mount('WORKERFS', { files: [ new File([j.file], name) ] }, '/in');
      var code = await ff.exec(buildArgs(name, o), o.timeout || -1);
      if(code !== 0) throw new Error('FFmpeg could not convert this video (code ' + code + ')');
      var data = await ff.readFile('out.mp4');
      if(!data || !data.length) throw new Error('FFmpeg produced an empty file');
      return new Blob([data], { type:'video/mp4' });
    } finally {
      try{ if(ff) ff.terminate(); }catch(x){}   /* frees the worker and its memory */
      busy(-1);
    }
  }
  function pump(){
    while(running < MAX_PARALLEL && queue.length){
      var j = queue.shift(); running++;
      runJob(j).then(j.res, j.rej).then(function(){ running--; pump(); });
    }
  }

  /* ---- Android app: native hardware compression in a foreground service ---- */
  var nat = {};
  function nativeAvailable(){ try{ return !!(window.AndroidCompress && window.AndroidCompress.isSupported()); }catch(e){ return false; } }
  window.gzNativeEvt = function(id, type, val){
    var j = nat[id]; if(!j) return;
    if(type === 'progress'){ try{ if(j.onProgress) j.onProgress(Math.round(Number(val) || 0)); }catch(e){} return; }
    delete nat[id];
    if(type === 'done'){
      /* /__/ paths are not touched by the service worker; MainActivity serves the compressed file from the phone's storage */
      fetch('/__/gz-native/' + id + '.mp4').then(function(r){ if(!r.ok) throw new Error('compressed file missing'); return r.blob(); })
        .then(function(b){ try{ window.AndroidCompress.release(id); }catch(e){} busy(-1); j.res(new Blob([b], { type:'video/mp4' })); },
              function(e){ try{ window.AndroidCompress.release(id); }catch(x){} busy(-1); j.rej(e); });
    } else {
      try{ window.AndroidCompress.release(id); }catch(e){}
      busy(-1); j.rej(new Error(String(val || 'native compression failed')));
    }
  };
  function nativeCompress(file, o, onProgress){
    return new Promise(function(res, rej){
      if(!o.w || !o.h) return rej(new Error('missing target size'));
      var id = 'n' + Date.now().toString(36) + Math.random().toString(36).slice(2, 6), ok = false;
      nat[id] = { onProgress: onProgress, res: res, rej: rej };
      busy(1);
      try{ ok = window.AndroidCompress.start(id, file.name || '', file.size, o.w, o.h, Math.round(o.videoBps || 1500000)); }catch(e){}
      if(!ok){ delete nat[id]; busy(-1); rej(new Error('video was not picked through the app')); return; }
      if(o.signal) o.signal.addEventListener('abort', function(){ try{ window.AndroidCompress.cancel(id); }catch(e){} });
    });
  }
  function wasmCompress(file, opts, onProgress){
    return new Promise(function(res, rej){
      if(!supported()) return rej(new Error('FFmpeg.wasm is not supported in this browser'));
      queue.push({ file: file, opts: opts || {}, onProgress: onProgress, res: res, rej: rej });
      pump();
    });
  }

  window.gzFFmpegSupported = function(){ return nativeAvailable() || supported(); };
  window.gzFFmpegCompress = function(file, opts, onProgress){
    if(nativeAvailable()){
      return nativeCompress(file, opts || {}, onProgress).catch(function(e){
        console.warn('native compression not used, falling back to FFmpeg.wasm:', e && e.message);
        return wasmCompress(file, opts, onProgress);
      });
    }
    return wasmCompress(file, opts, onProgress);
  };
})();
