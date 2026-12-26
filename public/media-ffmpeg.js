'use strict';

(() => {
  let ffmpegInstance = null;
  let loadPromise = null;
  let scriptPromise = null;

  function loadScriptOnce(src) {
    if (scriptPromise) return scriptPromise;
    scriptPromise = new Promise((resolve, reject) => {
      if (window.FFmpegWASM && window.FFmpegWASM.FFmpeg) {
        resolve();
        return;
      }
      const s = document.createElement('script');
      s.src = src;
      s.async = true;
      s.onload = () => resolve();
      s.onerror = () => {
        scriptPromise = null;
        reject(new Error('Dönüştürücü yüklenemedi. İnternet bağlantını kontrol edip tekrar dene.'));
      };
      document.head.appendChild(s);
    });
    return scriptPromise;
  }

  async function getFFmpeg(onStage) {
    if (ffmpegInstance && ffmpegInstance.loaded) return ffmpegInstance;
    if (loadPromise) return loadPromise;

    loadPromise = (async () => {
      if (onStage) onStage('Motor hazırlanıyor…');
      const origin = window.location.origin;
      await loadScriptOnce(`${origin}/vendor/ffmpeg/ffmpeg.js`);
      if (!window.FFmpegWASM || !window.FFmpegWASM.FFmpeg) {
        throw new Error('Tarayıcı dönüştürücüsü başlatılamadı.');
      }

      const ff = new window.FFmpegWASM.FFmpeg();
      await ff.load({
        coreURL: `${origin}/vendor/ffmpeg/ffmpeg-core.js`,
        wasmURL: `${origin}/vendor/ffmpeg/ffmpeg-core.wasm`,
      });
      ffmpegInstance = ff;
      return ff;
    })();

    try {
      return await loadPromise;
    } catch (err) {
      loadPromise = null;
      ffmpegInstance = null;
      throw err;
    }
  }

  function getSafeExt(filename) {
    const m = String(filename || '').toLowerCase().match(/\.([a-z0-9]{1,6})$/);
    return m ? m[1] : 'bin';
  }

  async function safeUnlink(ff, p) {
    try { await ff.deleteFile(p); } catch { /* ignore */ }
  }

  async function processWithFfmpeg(file, options = {}) {
    const {
      mode = 'full',
      startSec = 0,
      endSec = null,
      repeats = 1,
      format = 'mp3',
      durationSec = null,
      onStage = null,
      onProgress = null,
    } = options;

    const ff = await getFFmpeg(onStage);
    const ext = getSafeExt(file.name);
    const inFileName = `input.${ext}`;
    const mountDir = '/in';
    let inputPath = `${mountDir}/${inFileName}`;
    let mounted = false;

    const logLines = [];
    const onLog = ({ message }) => {
      if (message) {
        logLines.push(message);
        if (logLines.length > 40) logLines.shift();
      }
    };
    const onProg = ({ progress }) => {
      if (onProgress && Number.isFinite(progress)) {
        const pct = Math.max(0, Math.min(99, Math.round(progress * 100)));
        onProgress(pct);
      }
    };

    ff.on('log', onLog);
    ff.on('progress', onProg);

    const outName = format === 'mp3' ? 'clip.mp3' : 'clip.mp4';
    const isRange = mode === 'range' && Number.isFinite(endSec) && endSec > startSec;
    const clipDur = isRange ? endSec - startSec : (durationSec || 0);

    try {
      // Mount input file with WORKERFS (zero-copy streaming directly from disk; handles very large videos)
      try {
        try { await ff.createDir(mountDir); } catch { /* already exists */ }
        try { await ff.unmount(mountDir); } catch { /* not mounted */ }
        await ff.mount('WORKERFS', { blobs: [{ name: inFileName, data: file }] }, mountDir);
        mounted = true;
      } catch {
        // Fallback for browsers without WORKERFS support
        if (file.size > 350 * 1024 * 1024) {
          throw new Error('Bu tarayıcıda çok büyük video dosyası dönüştürülemedi.');
        }
        inputPath = `/${inFileName}`;
        const buf = new Uint8Array(await file.arrayBuffer());
        await ff.writeFile(inputPath, buf);
      }

      if (onStage) onStage('Hazırlanıyor…');

      let exitCode = 1;
      if (format === 'mp3') {
        // Auto-optimize size & speed for long recordings (64k mono >1h = 128k stereo equivalent for speech/recitation)
        const isVeryLong = clipDur > 3600 || file.size > 80 * 1024 * 1024;
        const isMedium = clipDur > 900 || file.size > 15 * 1024 * 1024;
        const bitrate = isVeryLong ? '64k' : (isMedium ? '96k' : '128k');
        const channels = isVeryLong ? '1' : '2';
        const args = ['-hide_banner', '-loglevel', 'error', '-y'];
        if (isRange) {
          args.push('-ss', String(startSec));
        }
        args.push('-i', inputPath);
        if (isRange) {
          args.push('-t', String(endSec - startSec));
        }
        args.push(
          '-vn',
          '-c:a', 'libmp3lame',
          '-b:a', bitrate,
          '-ar', '44100',
          '-ac', channels,
          outName
        );
        exitCode = await ff.exec(args);
      } else {
        // Try lossless copy first (instant even for long MKV/MOV/MP4)
        const copyArgs = ['-hide_banner', '-loglevel', 'error', '-y'];
        if (isRange) copyArgs.push('-ss', String(startSec));
        copyArgs.push('-i', inputPath);
        if (isRange) copyArgs.push('-t', String(endSec - startSec));
        copyArgs.push('-map', '0:v:0', '-map', '0:a:0?', '-c', 'copy', '-movflags', '+faststart', outName);

        exitCode = await ff.exec(copyArgs);
        if (exitCode !== 0) {
          await safeUnlink(ff, outName);
          const transArgs = ['-hide_banner', '-loglevel', 'error', '-y'];
          if (isRange) transArgs.push('-ss', String(startSec));
          transArgs.push('-i', inputPath);
          if (isRange) transArgs.push('-t', String(endSec - startSec));
          transArgs.push(
            '-map', '0:v:0',
            '-map', '0:a:0?',
            '-c:v', 'libx264',
            '-preset', 'ultrafast',
            '-crf', '23',
            '-pix_fmt', 'yuv420p',
            '-c:a', 'aac',
            '-b:a', '128k',
            '-movflags', '+faststart',
            outName
          );
          exitCode = await ff.exec(transArgs);
        }
      }

      if (exitCode !== 0) {
        const joined = logLines.join(' ').toLowerCase();
        if (format === 'mp4' && (joined.includes('matches no streams') || joined.includes('does not contain any stream'))) {
          throw new Error('Bu dosya yalnızca ses içeriyor. MP3 formatını seç.');
        }
        throw new Error('Dosya dönüştürülemedi. Geçerli bir ses veya video dosyası seçtiğinden emin ol.');
      }

      const clipBytes = await ff.readFile(outName);
      await safeUnlink(ff, outName);
      if (mounted) {
        try { await ff.unmount(mountDir); } catch { /* ignore */ }
        mounted = false;
      } else {
        await safeUnlink(ff, inputPath);
      }

      const clipBlob = new Blob([clipBytes], { type: format === 'mp3' ? 'audio/mpeg' : 'video/mp4' });
      if (clipBlob.size === 0) {
        throw new Error('Dosya boş oluştu. Lütfen farklı bir aralık veya dosya dene.');
      }

      if (repeats <= 1) {
        if (onProgress) onProgress(100);
        return clipBlob;
      }

      // Repeat 1x clip N times with zero-copy JS engine (0 extra WASM RAM!)
      if (format === 'mp3' && window.MediaMp3) {
        return await window.MediaMp3.processMp3(clipBlob, { mode: 'full', repeats });
      }
      if (format === 'mp4' && window.MediaMp4) {
        const looped = await window.MediaMp4.processMp4(clipBlob, { mode: 'full', repeats });
        if (looped) return looped;
      }

      // Fallback concat in WASM only if pure-JS repeat couldn't parse
      await ff.writeFile(outName, new Uint8Array(await clipBlob.arrayBuffer()));
      const listTxt = Array.from({ length: repeats }, () => `file '${outName}'`).join('\n') + '\n';
      await ff.writeFile('list.txt', new TextEncoder().encode(listTxt));
      const finalName = format === 'mp3' ? 'out.mp3' : 'out.mp4';
      const concatArgs = ['-hide_banner', '-loglevel', 'error', '-y', '-f', 'concat', '-safe', '0', '-i', 'list.txt', '-c', 'copy'];
      if (format === 'mp4') concatArgs.push('-movflags', '+faststart');
      concatArgs.push(finalName);
      const rc = await ff.exec(concatArgs);
      if (rc !== 0) {
        throw new Error('Tekrar birleştirme başarısız oldu.');
      }
      const finalBytes = await ff.readFile(finalName);
      await safeUnlink(ff, finalName);
      await safeUnlink(ff, outName);
      await safeUnlink(ff, 'list.txt');
      return new Blob([finalBytes], { type: format === 'mp3' ? 'audio/mpeg' : 'video/mp4' });
    } finally {
      ff.off('log', onLog);
      ff.off('progress', onProg);
      await safeUnlink(ff, outName);
      if (mounted) {
        try { await ff.unmount(mountDir); } catch { /* ignore */ }
      } else if (inputPath.startsWith('/input.')) {
        await safeUnlink(ff, inputPath);
      }
    }
  }

  async function processMultipleWithFfmpeg(items, options = {}) {
    const {
      repeats = 1,
      format = 'mp3',
      onStage = null,
      onProgress = null,
    } = options;

    if (!Array.isArray(items) || items.length < 2) {
      throw new Error('Birleştirme için en az 2 dosya seç.');
    }

    const ff = await getFFmpeg(onStage);
    const totalOnePass = items.reduce((acc, it) => {
      const d = it.mode === 'range' && it.endSec > it.startSec ? (it.endSec - it.startSec) : (it.durationSec || 0);
      return acc + d;
    }, 0);

    const isVeryLong = totalOnePass > 3600;
    const bitrate = isVeryLong ? '64k' : (totalOnePass > 900 ? '96k' : '128k');
    const channels = isVeryLong ? '1' : '2';

    const logLines = [];
    const onLog = ({ message }) => {
      if (message) {
        logLines.push(message);
        if (logLines.length > 40) logLines.shift();
      }
    };
    let activeIdx = 0;
    const onProg = ({ progress }) => {
      if (onProgress && Number.isFinite(progress)) {
        const overall = ((activeIdx + Math.max(0, Math.min(1, progress))) / items.length) * 95;
        onProgress(Math.min(95, Math.round(overall)));
      }
    };

    ff.on('log', onLog);
    ff.on('progress', onProg);

    const clipBlobs = [];
    const mountDir = '/in';
    const extOut = format === 'mp3' ? 'mp3' : 'mp4';

    try {
      for (let i = 0; i < items.length; i++) {
        activeIdx = i;
        const item = items[i];
        const file = item.file;
        const ext = getSafeExt(file.name);
        const inName = `in_${i}.${ext}`;
        const outName = `clip_${i}.${extOut}`;
        let inputPath = `${mountDir}/${inName}`;
        let mounted = false;

        if (onStage) onStage(`Video ${i + 1}/${items.length} hazırlanıyor…`);

        try {
          try { await ff.createDir(mountDir); } catch { /* exists */ }
          try { await ff.unmount(mountDir); } catch { /* not mounted */ }
          await ff.mount('WORKERFS', { blobs: [{ name: inName, data: file }] }, mountDir);
          mounted = true;
        } catch {
          inputPath = `/${inName}`;
          await ff.writeFile(inputPath, new Uint8Array(await file.arrayBuffer()));
        }

        const isRange = item.mode === 'range' && Number.isFinite(item.endSec) && item.endSec > item.startSec;
        const args = ['-hide_banner', '-loglevel', 'error', '-y'];
        if (isRange) args.push('-ss', String(item.startSec));
        args.push('-i', inputPath);
        if (isRange) args.push('-t', String(item.endSec - item.startSec));

        if (format === 'mp3') {
          args.push('-vn', '-c:a', 'libmp3lame', '-compression_level', '7', '-b:a', bitrate, '-ar', '44100', '-ac', channels, outName);
        } else {
          args.push(
            '-map', '0:v:0',
            '-map', '0:a:0?',
            '-vf', 'scale=1280:720:force_original_aspect_ratio=decrease,pad=1280:720:(ow-iw)/2:(oh-ih)/2,fps=30,format=yuv420p',
            '-video_track_timescale', '90000',
            '-c:v', 'libx264',
            '-preset', 'ultrafast',
            '-crf', '23',
            '-c:a', 'aac',
            '-b:a', '128k',
            '-ar', '44100',
            '-ac', '2',
            '-movflags', '+faststart',
            outName
          );
        }

        const rc = await ff.exec(args);
        if (mounted) {
          try { await ff.unmount(mountDir); } catch { /* ignore */ }
        } else {
          await safeUnlink(ff, inputPath);
        }

        if (rc !== 0) {
          await safeUnlink(ff, outName);
          const joined = logLines.join(' ').toLowerCase();
          if (format === 'mp4' && (joined.includes('matches no streams') || joined.includes('does not contain any stream'))) {
            throw new Error(`Video ${i + 1} yalnızca ses içeriyor. MP3 formatını seç.`);
          }
          throw new Error(`Video ${i + 1} işlenemedi.`);
        }

        const bytes = await ff.readFile(outName);
        await safeUnlink(ff, outName);
        clipBlobs.push(new Blob([bytes], { type: format === 'mp3' ? 'audio/mpeg' : 'video/mp4' }));
      }

      if (onStage) onStage('Birleştiriliyor…');

      if (format === 'mp3' && window.MediaMp3) {
        // Strip headers from each normalized CBR MP3 clip and zero-copy repeat N times
        const cleanSlices = [];
        for (const cb of clipBlobs) {
          const single = await window.MediaMp3.processMp3(cb, { mode: 'full', repeats: 1 });
          cleanSlices.push(single);
        }
        const parts = [];
        for (let r = 0; r < repeats; r++) {
          for (const s of cleanSlices) parts.push(s);
        }
        if (onProgress) onProgress(100);
        return new Blob(parts, { type: 'audio/mpeg' });
      }

      // Merge 1x combined MP4 cleanly inside FFmpeg, then zero-copy repeat N times via MediaMp4
      for (let i = 0; i < clipBlobs.length; i++) {
        await ff.writeFile(`m_${i}.${extOut}`, new Uint8Array(await clipBlobs[i].arrayBuffer()));
      }
      const listTxt = clipBlobs.map((_, i) => `file 'm_${i}.${extOut}'`).join('\n') + '\n';
      await ff.writeFile('merge_list.txt', new TextEncoder().encode(listTxt));
      const mergedName = `merged.${extOut}`;
      const mArgs = ['-hide_banner', '-loglevel', 'error', '-y', '-f', 'concat', '-safe', '0', '-i', 'merge_list.txt', '-c', 'copy'];
      if (format === 'mp4') mArgs.push('-movflags', '+faststart');
      mArgs.push(mergedName);

      const mrc = await ff.exec(mArgs);
      for (let i = 0; i < clipBlobs.length; i++) await safeUnlink(ff, `m_${i}.${extOut}`);
      await safeUnlink(ff, 'merge_list.txt');
      if (mrc !== 0) throw new Error('Videolar birleştirilemedi.');

      const mergedBytes = await ff.readFile(mergedName);
      await safeUnlink(ff, mergedName);
      const mergedBlob = new Blob([mergedBytes], { type: format === 'mp3' ? 'audio/mpeg' : 'video/mp4' });

      if (repeats <= 1) {
        if (onProgress) onProgress(100);
        return mergedBlob;
      }

      if (format === 'mp4' && window.MediaMp4) {
        const looped = await window.MediaMp4.processMp4(mergedBlob, { mode: 'full', repeats });
        if (looped) {
          if (onProgress) onProgress(100);
          return looped;
        }
      }

      await ff.writeFile(mergedName, new Uint8Array(await mergedBlob.arrayBuffer()));
      const repTxt = Array.from({ length: repeats }, () => `file '${mergedName}'`).join('\n') + '\n';
      await ff.writeFile('rep_list.txt', new TextEncoder().encode(repTxt));
      const finalName = `final.${extOut}`;
      const rArgs = ['-hide_banner', '-loglevel', 'error', '-y', '-f', 'concat', '-safe', '0', '-i', 'rep_list.txt', '-c', 'copy'];
      if (format === 'mp4') rArgs.push('-movflags', '+faststart');
      rArgs.push(finalName);
      const rrc = await ff.exec(rArgs);
      await safeUnlink(ff, mergedName);
      await safeUnlink(ff, 'rep_list.txt');
      if (rrc !== 0) throw new Error('Tekrar birleştirme başarısız oldu.');
      const finalBytes = await ff.readFile(finalName);
      await safeUnlink(ff, finalName);
      if (onProgress) onProgress(100);
      return new Blob([finalBytes], { type: format === 'mp3' ? 'audio/mpeg' : 'video/mp4' });
    } finally {
      ff.off('log', onLog);
      ff.off('progress', onProg);
    }
  }

  window.MediaFfmpeg = { processWithFfmpeg, processMultipleWithFfmpeg };
})();
