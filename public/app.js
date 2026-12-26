'use strict';

(() => {
  const form = document.getElementById('loop-form');
  const dropzone = document.getElementById('file-dropzone');
  const fileInput = document.getElementById('file-input');
  const dropzoneText = document.getElementById('dropzone-text');
  const dropzoneHint = document.getElementById('dropzone-hint');
  const fileMeta = document.getElementById('file-meta');
  const fileNameEl = document.getElementById('file-name');
  const fileDurationEl = document.getElementById('file-duration');

  const modeFullBtn = document.getElementById('mode-full');
  const modeRangeBtn = document.getElementById('mode-range');
  const rangePanel = document.getElementById('range-panel');
  const startInput = document.getElementById('start-input');
  const endInput = document.getElementById('end-input');

  const sliderWrap = document.getElementById('range-slider-wrap');
  const sliderStart = document.getElementById('slider-start');
  const sliderEnd = document.getElementById('slider-end');
  const sliderFill = document.getElementById('slider-fill');

  const repeatInput = document.getElementById('repeat-input');
  const repeatMinusBtn = document.getElementById('repeat-minus');
  const repeatPlusBtn = document.getElementById('repeat-plus');
  const totalDurationEl = document.getElementById('total-duration');

  const formatMp3Btn = document.getElementById('format-mp3');
  const formatMp4Btn = document.getElementById('format-mp4');

  const downloadBtn = document.getElementById('download-btn');
  const downloadSpinner = document.getElementById('download-spinner');
  const downloadLabel = document.getElementById('download-label');
  const statusMsg = document.getElementById('status-msg');

  const state = {
    mode: 'full',
    format: 'mp3',
    file: null,
    duration: null,
    hasVideo: true,
    busy: false,
    lastBlobUrl: null,
    revokeTimer: null,
  };

  function formatClock(totalSeconds) {
    const s = Math.max(0, Math.floor(totalSeconds));
    const h = Math.floor(s / 3600);
    const m = Math.floor((s % 3600) / 60);
    const r = s % 60;
    if (h > 0) {
      return `${h}:${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
    }
    return `${String(m).padStart(2, '0')}:${String(r).padStart(2, '0')}`;
  }

  function parseClock(text) {
    if (typeof text !== 'string') return null;
    const clean = text.trim();
    if (!clean) return null;
    if (/^\d+$/.test(clean)) {
      return parseInt(clean, 10) * 60;
    }
    const parts = clean.split(':').map((p) => p.trim());
    if (parts.length < 2 || parts.length > 3) return null;
    if (parts.some((p) => !/^\d+$/.test(p))) return null;
    const nums = parts.map((p) => parseInt(p, 10));
    if (nums.length === 2) {
      const [m, s] = nums;
      if (s >= 60) return null;
      return m * 60 + s;
    }
    const [h, m, s] = nums;
    if (m >= 60 || s >= 60) return null;
    return h * 3600 + m * 60 + s;
  }

  function formatTotalDuration(totalSeconds) {
    if (!Number.isFinite(totalSeconds) || totalSeconds <= 0) return null;
    const total = Math.round(totalSeconds);
    const hoursFloat = total / 3600;
    const h = Math.floor(total / 3600);
    const m = Math.floor((total % 3600) / 60);
    const s = total % 60;

    if (total < 60) {
      return `${s} sn`;
    }
    if (h === 0) {
      const hrStr = hoursFloat.toFixed(2).replace('.', ',');
      return `${m} dk · ${hrStr} saat`;
    }
    if (m === 0) {
      return `${h} saat`;
    }
    return `${h} saat ${m} dk`;
  }

  function formatSize(bytes) {
    if (bytes < 1024 * 1024) return `${Math.max(1, Math.round(bytes / 1024))} KB`;
    if (bytes < 1024 * 1024 * 1024) {
      return `${(bytes / (1024 * 1024)).toFixed(1).replace('.', ',')} MB`;
    }
    return `${(bytes / (1024 * 1024 * 1024)).toFixed(2).replace('.', ',')} GB`;
  }

  function sanitizeFilename(origName, repeats, ext) {
    const raw = String(origName || 'kuran');
    const dot = raw.lastIndexOf('.');
    const stem = dot > 0 ? raw.slice(0, dot) : raw;
    const base = stem
      .normalize('NFKD')
      .replace(/[\u0300-\u036f]/g, '')
      .replace(/[^\w\s-]/g, '')
      .trim()
      .replace(/\s+/g, '-')
      .slice(0, 60) || 'kuran';
    const suffix = repeats > 1 ? `-${repeats}x` : '';
    return `${base}${suffix}.${ext}`;
  }

  function clearStatus() {
    statusMsg.hidden = true;
    statusMsg.classList.remove('is-ready');
    statusMsg.textContent = '';
  }

  function setError(msg) {
    statusMsg.classList.remove('is-ready');
    if (!msg) {
      statusMsg.hidden = true;
      statusMsg.textContent = '';
    } else {
      statusMsg.hidden = false;
      statusMsg.textContent = msg;
    }
  }

  function setReadyFallback(url, filename, sizeBytes) {
    statusMsg.classList.add('is-ready');
    statusMsg.hidden = false;
    statusMsg.textContent = '';

    const prefix = document.createTextNode(`Hazır (${formatSize(sizeBytes)}) · `);
    const link = document.createElement('a');
    link.href = url;
    link.download = filename;
    link.className = 'status-link';
    link.textContent = 'İndirme başlamadıysa tıkla';
    statusMsg.appendChild(prefix);
    statusMsg.appendChild(link);
  }

  function setBusy(busy, label = 'İndir') {
    state.busy = busy;
    downloadBtn.disabled = busy;
    downloadSpinner.hidden = !busy;
    downloadLabel.textContent = label;
  }

  function revokeOldBlobUrl() {
    if (state.revokeTimer) {
      clearTimeout(state.revokeTimer);
      state.revokeTimer = null;
    }
    if (state.lastBlobUrl) {
      URL.revokeObjectURL(state.lastBlobUrl);
      state.lastBlobUrl = null;
    }
  }

  function triggerBlobDownload(blob, filename) {
    revokeOldBlobUrl();
    const url = URL.createObjectURL(blob);
    state.lastBlobUrl = url;

    const a = document.createElement('a');
    a.href = url;
    a.download = filename;
    a.style.display = 'none';
    document.body.appendChild(a);
    a.click();
    document.body.removeChild(a);

    // Keep URL alive long enough for Safari/iOS to stream large files to disk
    state.revokeTimer = setTimeout(() => {
      if (state.lastBlobUrl === url) {
        URL.revokeObjectURL(url);
        state.lastBlobUrl = null;
      }
    }, 5 * 60 * 1000);

    return url;
  }

  function getClipSeconds() {
    if (state.mode === 'full') {
      return state.duration && state.duration > 0 ? state.duration : null;
    }
    const startSec = parseClock(startInput.value);
    const endSec = parseClock(endInput.value);
    if (startSec === null || endSec === null || endSec <= startSec) return null;
    return endSec - startSec;
  }

  function updateTotalDuration() {
    const clipSec = getClipSeconds();
    const repeats = parseInt(repeatInput.value, 10);
    if (!clipSec || !Number.isInteger(repeats) || repeats < 1) {
      totalDurationEl.textContent = '—';
      totalDurationEl.classList.add('is-empty');
      return;
    }
    const formatted = formatTotalDuration(clipSec * repeats);
    if (!formatted) {
      totalDurationEl.textContent = '—';
      totalDurationEl.classList.add('is-empty');
      return;
    }
    totalDurationEl.textContent = formatted;
    totalDurationEl.classList.remove('is-empty');
  }

  function updateSliderVisual() {
    const max = Number(sliderStart.max) || 1;
    const s = Number(sliderStart.value);
    const e = Number(sliderEnd.value);
    sliderFill.style.left = `${(s / max) * 100}%`;
    sliderFill.style.right = `${100 - (e / max) * 100}%`;
  }

  function syncSlidersToDuration(duration) {
    if (!duration || duration <= 1) {
      sliderWrap.hidden = true;
      return;
    }
    sliderStart.max = String(duration);
    sliderEnd.max = String(duration);

    let s = parseClock(startInput.value);
    let e = parseClock(endInput.value);
    if (s === null || s < 0 || s >= duration) s = 0;
    if (e === null || e <= s || e > duration) e = duration;

    sliderStart.value = String(s);
    sliderEnd.value = String(e);
    startInput.value = formatClock(s);
    endInput.value = formatClock(e);
    sliderWrap.hidden = false;
    updateSliderVisual();
  }

  function setMode(mode) {
    state.mode = mode;
    const isRange = mode === 'range';
    modeFullBtn.classList.toggle('is-active', !isRange);
    modeFullBtn.setAttribute('aria-checked', String(!isRange));
    modeRangeBtn.classList.toggle('is-active', isRange);
    modeRangeBtn.setAttribute('aria-checked', String(isRange));
    rangePanel.hidden = !isRange;
    if (isRange && state.duration) {
      syncSlidersToDuration(state.duration);
    }
    updateTotalDuration();
  }

  function setFormat(format) {
    if (format === 'mp4' && !state.hasVideo) return;
    state.format = format;
    const isMp3 = format === 'mp3';
    formatMp3Btn.classList.toggle('is-active', isMp3);
    formatMp3Btn.setAttribute('aria-checked', String(isMp3));
    formatMp4Btn.classList.toggle('is-active', !isMp3);
    formatMp4Btn.setAttribute('aria-checked', String(!isMp3));
  }

  function probeLocalMedia(file) {
    return new Promise((resolve) => {
      const objectUrl = URL.createObjectURL(file);
      const isAudioHint = file.type.startsWith('audio/') || /\.(mp3|m4a|opus|wav|ogg|oga|aac|flac|wma|amr)$/i.test(file.name);
      const el = document.createElement(isAudioHint ? 'audio' : 'video');
      el.preload = 'metadata';
      el.muted = true;

      let done = false;
      const finish = (result) => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        el.removeAttribute('src');
        el.load();
        URL.revokeObjectURL(objectUrl);
        resolve(result);
      };

      const timer = setTimeout(() => finish({ duration: null, hasVideo: !isAudioHint }), 6000);

      el.onloadedmetadata = () => {
        const dur = Number.isFinite(el.duration) && el.duration > 0 ? Math.round(el.duration) : null;
        const hasVideo = !isAudioHint && el.videoWidth > 0;
        finish({ duration: dur, hasVideo });
      };

      el.onerror = () => finish({ duration: null, hasVideo: !isAudioHint });
      el.src = objectUrl;
    });
  }

  async function selectFile(file) {
    clearStatus();
    if (!file) return;

    if (file.size <= 0) {
      setError('Seçilen dosya boş.');
      return;
    }

    state.file = file;
    dropzone.classList.add('has-file');
    dropzoneText.textContent = 'Teyze burada seç dosyayı';
    dropzoneHint.textContent = formatSize(file.size);

    fileMeta.hidden = false;
    fileNameEl.textContent = file.name;
    fileDurationEl.textContent = '…';

    const info = await probeLocalMedia(file);
    if (state.file !== file) return;

    state.duration = info.duration;
    state.hasVideo = info.hasVideo;

    formatMp4Btn.disabled = !info.hasVideo;
    formatMp4Btn.title = info.hasVideo ? '' : 'MP4 çıktısı için video dosyası seç';
    if (!info.hasVideo && state.format === 'mp4') {
      setFormat('mp3');
    }

    if (info.duration) {
      fileDurationEl.textContent = formatClock(info.duration);
      startInput.value = formatClock(0);
      endInput.value = formatClock(info.duration);
      syncSlidersToDuration(info.duration);
    } else {
      fileDurationEl.textContent = '—';
      sliderWrap.hidden = true;
    }

    updateTotalDuration();
  }

  dropzone.addEventListener('click', () => {
    if (!state.busy) fileInput.click();
  });

  dropzone.addEventListener('keydown', (ev) => {
    if ((ev.key === 'Enter' || ev.key === ' ') && !state.busy) {
      ev.preventDefault();
      fileInput.click();
    }
  });

  fileInput.addEventListener('change', () => {
    const file = fileInput.files && fileInput.files[0];
    if (file) selectFile(file);
  });

  ['dragenter', 'dragover'].forEach((evt) => {
    dropzone.addEventListener(evt, (ev) => {
      ev.preventDefault();
      dropzone.classList.add('is-dragover');
    });
  });

  ['dragleave', 'drop'].forEach((evt) => {
    dropzone.addEventListener(evt, (ev) => {
      ev.preventDefault();
      dropzone.classList.remove('is-dragover');
    });
  });

  dropzone.addEventListener('drop', (ev) => {
    const file = ev.dataTransfer && ev.dataTransfer.files && ev.dataTransfer.files[0];
    if (file && !state.busy) selectFile(file);
  });

  modeFullBtn.addEventListener('click', () => setMode('full'));
  modeRangeBtn.addEventListener('click', () => setMode('range'));

  formatMp3Btn.addEventListener('click', () => setFormat('mp3'));
  formatMp4Btn.addEventListener('click', () => setFormat('mp4'));

  function normalizeRangeInputs() {
    if (!state.duration || state.duration <= 1) return;
    const dur = state.duration;
    let s = parseClock(startInput.value);
    let e = parseClock(endInput.value);
    if (s === null || s < 0) s = 0;
    if (s > dur - 1) s = dur - 1;
    if (e === null || e > dur) e = dur;
    if (e <= s) e = Math.min(dur, s + 1);
    startInput.value = formatClock(s);
    endInput.value = formatClock(e);
    sliderStart.value = String(s);
    sliderEnd.value = String(e);
    updateSliderVisual();
    updateTotalDuration();
  }

  function updateStepperButtons() {
    const val = parseInt(repeatInput.value, 10) || 1;
    repeatMinusBtn.disabled = val <= 1;
    repeatPlusBtn.disabled = val >= 500;
  }

  function setRepeatValue(val) {
    const clamped = Math.max(1, Math.min(500, Math.round(val)));
    repeatInput.value = String(clamped);
    updateStepperButtons();
    updateTotalDuration();
  }

  function attachStepper(btn, delta) {
    let holdTimeout = null;
    let holdInterval = null;
    const stop = () => {
      if (holdTimeout) { clearTimeout(holdTimeout); holdTimeout = null; }
      if (holdInterval) { clearInterval(holdInterval); holdInterval = null; }
    };
    const step = () => {
      if (state.busy || btn.disabled) { stop(); return; }
      const cur = parseInt(repeatInput.value, 10) || 1;
      setRepeatValue(cur + delta);
    };
    btn.addEventListener('pointerdown', (ev) => {
      ev.preventDefault();
      step();
      stop();
      holdTimeout = setTimeout(() => {
        holdInterval = setInterval(step, 85);
      }, 420);
    });
    ['pointerup', 'pointerleave', 'pointercancel'].forEach((evt) => {
      btn.addEventListener(evt, stop);
    });
    btn.addEventListener('keydown', (ev) => {
      if (ev.key === 'Enter' || ev.key === ' ') {
        ev.preventDefault();
        step();
      }
    });
  }

  startInput.addEventListener('input', () => {
    const sec = parseClock(startInput.value);
    if (sec !== null && state.duration && state.duration > 1) {
      const maxStart = state.duration - 1;
      const clampedStart = Math.max(0, Math.min(sec, maxStart));
      if (sec > maxStart) {
        startInput.value = formatClock(clampedStart);
      }
      const curEnd = Math.max(clampedStart + 1, Math.min(state.duration, Number(sliderEnd.value) || state.duration));
      sliderStart.value = String(clampedStart);
      sliderEnd.value = String(curEnd);
      const parsedEnd = parseClock(endInput.value);
      if (parsedEnd !== null && parsedEnd <= clampedStart) {
        endInput.value = formatClock(curEnd);
      }
      updateSliderVisual();
    }
    updateTotalDuration();
  });

  endInput.addEventListener('input', () => {
    const sec = parseClock(endInput.value);
    if (sec !== null && state.duration && state.duration > 1) {
      const clampedEnd = Math.max(1, Math.min(sec, state.duration));
      if (sec > state.duration) {
        endInput.value = formatClock(clampedEnd);
      }
      const curStart = Math.min(clampedEnd - 1, Math.max(0, Number(sliderStart.value) || 0));
      sliderStart.value = String(curStart);
      sliderEnd.value = String(clampedEnd);
      updateSliderVisual();
    }
    updateTotalDuration();
  });

  startInput.addEventListener('blur', normalizeRangeInputs);
  endInput.addEventListener('blur', normalizeRangeInputs);

  sliderStart.addEventListener('input', () => {
    let s = Number(sliderStart.value);
    const e = Number(sliderEnd.value);
    if (s >= e) {
      s = Math.max(0, e - 1);
      sliderStart.value = String(s);
    }
    startInput.value = formatClock(s);
    updateSliderVisual();
    updateTotalDuration();
  });

  sliderEnd.addEventListener('input', () => {
    let e = Number(sliderEnd.value);
    const s = Number(sliderStart.value);
    if (e <= s) {
      e = Math.min(Number(sliderEnd.max), s + 1);
      sliderEnd.value = String(e);
    }
    endInput.value = formatClock(e);
    updateSliderVisual();
    updateTotalDuration();
  });

  repeatInput.addEventListener('input', () => {
    const val = parseInt(repeatInput.value, 10);
    if (Number.isFinite(val) && val > 500) {
      repeatInput.value = '500';
    }
    updateStepperButtons();
    updateTotalDuration();
  });

  repeatInput.addEventListener('blur', () => {
    const val = parseInt(repeatInput.value, 10);
    setRepeatValue(Number.isFinite(val) ? val : 1);
  });

  attachStepper(repeatMinusBtn, -1);
  attachStepper(repeatPlusBtn, 1);
  updateStepperButtons();

  form.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    if (state.busy) return;
    clearStatus();
    if (state.mode === 'range') normalizeRangeInputs();

    if (!state.file) {
      setError('Önce 2. adımdan bir ses veya video dosyası seç.');
      dropzone.focus();
      return;
    }

    const repeats = parseInt(repeatInput.value, 10);
    if (!Number.isInteger(repeats) || repeats < 1 || repeats > 500) {
      setError('Tekrar sayısı 1 ile 500 arasında olmalıdır.');
      repeatInput.focus();
      return;
    }

    let startSec = 0;
    let endSec = null;
    if (state.mode === 'range') {
      startSec = parseClock(startInput.value);
      endSec = parseClock(endInput.value);
      if (startSec === null || endSec === null) {
        setError('Dakika aralığını 00:00 biçiminde gir.');
        return;
      }
      if (endSec <= startSec) {
        setError('Bitiş süresi başlangıç süresinden büyük olmalıdır.');
        return;
      }
      if (state.duration && endSec > state.duration) {
        setError(`Bitiş süresi dosya süresini (${formatClock(state.duration)}) aşamaz.`);
        return;
      }
    }

    setBusy(true, 'Hazırlanıyor…');

    try {
      const file = state.file;
      let outBlob = null;

      // Fast path 1: Pure-JS Zero-Copy MP3 (instant, 0 network upload, handles 10+ hour files)
      if (state.format === 'mp3' && window.MediaMp3 && (await window.MediaMp3.canHandleMp3(file))) {
        outBlob = await window.MediaMp3.processMp3(file, {
          mode: state.mode,
          startSec,
          endSec,
          repeats,
          onProgress: (pct) => {
            if (pct > 0 && pct < 100) setBusy(true, `Hazırlanıyor %${pct}…`);
          },
        });
      }

      // Fast path 2: Pure-JS Zero-Copy MP4 (instant, 0 network upload, handles 10+ hour videos)
      if (!outBlob && state.format === 'mp4' && window.MediaMp4 && (await window.MediaMp4.canHandleMp4(file))) {
        outBlob = await window.MediaMp4.processMp4(file, {
          mode: state.mode,
          startSec,
          endSec,
          repeats,
          onProgress: (pct) => {
            if (pct > 0 && pct < 100) setBusy(true, `Hazırlanıyor %${pct}…`);
          },
        });
      }

      // Universal path 3: Self-hosted in-browser FFmpeg.wasm + WORKERFS (0 network upload!)
      // Converts M4A/OPUS/WebM/WAV/MP4->MP3 or MKV/WebM/MOV->MP4 locally, then repeats zero-copy
      if (!outBlob) {
        if (!window.MediaFfmpeg) {
          throw new Error('Dönüştürücü modülü yüklenemedi. Sayfayı yenileyip tekrar dene.');
        }
        outBlob = await window.MediaFfmpeg.processWithFfmpeg(file, {
          mode: state.mode,
          startSec,
          endSec,
          repeats,
          format: state.format,
          durationSec: state.duration,
          onStage: (text) => setBusy(true, text),
          onProgress: (pct) => {
            if (pct > 0 && pct < 100) setBusy(true, `Hazırlanıyor %${pct}…`);
          },
        });
      }

      const filename = sanitizeFilename(file.name, repeats, state.format);
      const url = triggerBlobDownload(outBlob, filename);
      setReadyFallback(url, filename, outBlob.size);
      setBusy(false, 'İndir');
    } catch (err) {
      setBusy(false, 'İndir');
      const msg = err && err.message
        ? err.message
        : 'Dosya hazırlanamadı. Lütfen tekrar dene.';
      setError(msg);
    }
  });

  updateTotalDuration();
})();
