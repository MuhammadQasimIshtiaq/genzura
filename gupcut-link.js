/* Gupcut link: "Edit in Gupcut" for Gupzy uploads. Opens the editor with the picked video and gets the edited file back. */
(function(){
  var URLG='https://gupcut.gupzy.com/', ORIGIN='https://gupcut.gupzy.com';
  function open(files){
    return new Promise(function(done){
      var w=null;try{w=window.open(URLG,'gupcut');}catch(e){}
      if(!w){done({err:'blocked'});return;}
      var fin=false,sent=false;
      function end(r){if(fin)return;fin=true;window.removeEventListener('message',on);clearInterval(iv);done(r);}
      function on(ev){
        if(ev.origin!==ORIGIN||ev.source!==w||!ev.data||!ev.data.gupcut)return;
        if(ev.data.gupcut==='ready'&&!sent){sent=true;w.postMessage({gupcut:'files',files:files},ORIGIN);}
        else if(ev.data.gupcut==='result'){var b=ev.data.blob;end({file:new File([b],ev.data.name||'gupcut.mp4',{type:b.type||'video/mp4'})});}
      }
      window.addEventListener('message',on);
      var iv=setInterval(function(){if(w.closed)setTimeout(function(){end({closed:true})},700);},800);
    });
  }
  function ui(file){
    return new Promise(function(res){
      var d=document.createElement('div');
      d.style.cssText='position:fixed;inset:0;z-index:2147483000;background:rgba(0,0,0,.6);display:flex;align-items:flex-end;justify-content:center;font-family:system-ui,sans-serif';
      d.innerHTML='<div style="width:100%;max-width:520px;background:#1b1b1f;color:#fff;border-radius:18px 18px 0 0;padding:18px 16px calc(18px + env(safe-area-inset-bottom,0px))"><div id="gcT" style="font-weight:800;font-size:16px;margin-bottom:4px">Edit before you upload?</div><div id="gcS" style="font-size:12.5px;color:#a8a8b3;line-height:1.5;margin-bottom:14px">Trim, add text, filters and music in Gupcut. Your edited video comes back here.</div><button id="gcE" style="width:100%;padding:13px;border:0;border-radius:24px;background:#22d3ee;color:#04222a;font-weight:700;font-size:15px;margin-bottom:8px;cursor:pointer">✂ Edit in Gupcut</button><button id="gcC" style="width:100%;padding:13px;border:0;border-radius:24px;background:#2b2b2f;color:#fff;font-weight:600;font-size:15px;cursor:pointer">Continue without editing</button></div>';
      document.body.appendChild(d);
      var q=function(i){return d.querySelector('#'+i)};
      function close(f){d.remove();res(f)}
      q('gcC').onclick=function(){close(file)};
      q('gcE').onclick=function(){
        q('gcT').textContent='Gupcut is open…';q('gcS').textContent='Edit your video, then tap Export in Gupcut. You will return here automatically.';
        q('gcE').style.display='none';q('gcC').textContent='Skip, use original video';
        open([file]).then(function(r){
          if(r.file){close(r.file);return;}
          if(r.err&&window.toast)try{toast('Gupcut could not open here. Using the original video.')}catch(e){}
          close(file);
        });
      };
    });
  }
  window.gzOpenGupcut=function(){try{window.open(URLG,'_blank')||(location.href=URLG)}catch(e){location.href=URLG}};
  window.gzAskGupcut=function(file){
    if(!file||!/^video\//.test(file.type||'')&&!/\.(mp4|mov|webm|m4v|3gp|mkv)$/i.test(file.name||''))return Promise.resolve(file);
    return ui(file);
  };
})();
