'use strict';

(() => {
  const MAX_UPLOAD_BYTES = 180 * 1024 * 1024;
  const CHUNK_SIZE = 2 * 1024 * 1024; // 2 MiB chunks (rock-solid on iOS/Safari & mobile networks)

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
    return `${(bytes / (1024 * 1024)).toFixed(1).replace('.', ',')} MB`;
  }

  function setStatus(msg) {
    if (!msg) {
      statusMsg.hidden = true;
      statusMsg.textContent = '';
    } else {
      statusMsg.hidden = false;
      statusMsg.textContent = msg;
    }
  }

  function setBusy(busy, label = 'İndir') {
    state.busy = busy;
    downloadBtn.disabled = busy;
    downloadSpinner.hidden = !busy;
    downloadLabel.textContent = label;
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

  function readBlobAsArrayBuffer(blob) {
    if (typeof blob.arrayBuffer === 'function') {
      return blob.arrayBuffer().catch(() => new Promise((resolve, reject) => {
        const reader = new FileReader();
        reader.onload = () => resolve(reader.result);
        reader.onerror = () => reject(new Error('Dosya okunamadı.'));
        reader.readAsArrayBuffer(blob);
      }));
    }
    return new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(reader.result);
      reader.onerror = () => reject(new Error('Dosya okunamadı.'));
      reader.readAsArrayBuffer(blob);
    });
  }

  function sendChunkWithRetry(jobId, arrayBuffer, maxRetries = 2) {
    const attempt = (n) => new Promise((resolve, reject) => {
      const xhr = new XMLHttpRequest();
      xhr.open('POST', `/api/upload/chunk/${encodeURIComponent(jobId)}`, true);
      xhr.setRequestHeader('Content-Type', 'application/octet-stream');
      xhr.timeout = 90000;
      xhr.onload = () => {
        if (xhr.status >= 200 && xhr.status < 300) {
          resolve();
        } else {
          let msg = 'Dosya yüklenemedi.';
          try {
            const parsed = JSON.parse(xhr.responseText);
            if (parsed && parsed.error) msg = parsed.error;
          } catch {
            // ignore
          }
          reject(new Error(msg));
        }
      };
      xhr.onerror = () => reject(new Error('Bağlantı kesildi. Lütfen tekrar dene.'));
      xhr.ontimeout = () => reject(new Error('Yükleme zaman aşımına uğradı. Lütfen tekrar dene.'));
      xhr.send(new Uint8Array(arrayBuffer));
    }).catch((err) => {
      if (n < maxRetries) {
        return new Promise((r) => setTimeout(r, 700)).then(() => attempt(n + 1));
      }
      throw err;
    });

    return attempt(0);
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
    setStatus('');
    if (!file) return;

    if (file.size <= 0) {
      setStatus('Seçilen dosya boş.');
      return;
    }
    if (file.size > MAX_UPLOAD_BYTES) {
      setStatus(`Dosya en fazla ${Math.round(MAX_UPLOAD_BYTES / (1024 * 1024))} MB olabilir.`);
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

  startInput.addEventListener('input', () => {
    const sec = parseClock(startInput.value);
    if (sec !== null && state.duration) {
      const clamped = Math.max(0, Math.min(sec, Number(sliderEnd.value) - 1));
      sliderStart.value = String(clamped);
      updateSliderVisual();
    }
    updateTotalDuration();
  });

  endInput.addEventListener('input', () => {
    const sec = parseClock(endInput.value);
    if (sec !== null && state.duration) {
      const clamped = Math.min(state.duration, Math.max(sec, Number(sliderStart.value) + 1));
      sliderEnd.value = String(clamped);
      updateSliderVisual();
    }
    updateTotalDuration();
  });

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

  repeatInput.addEventListener('input', updateTotalDuration);

  form.addEventListener('submit', async (ev) => {
    ev.preventDefault();
    if (state.busy) return;
    setStatus('');

    if (!state.file) {
      setStatus('Önce 2. adımdan bir ses veya video dosyası seç.');
      dropzone.focus();
      return;
    }

    const repeats = parseInt(repeatInput.value, 10);
    if (!Number.isInteger(repeats) || repeats < 1 || repeats > 500) {
      setStatus('Tekrar sayısı 1 ile 500 arasında olmalıdır.');
      repeatInput.focus();
      return;
    }

    const payload = {
      mode: state.mode,
      repeats,
      format: state.format,
    };

    if (state.mode === 'range') {
      const startSec = parseClock(startInput.value);
      const endSec = parseClock(endInput.value);
      if (startSec === null || endSec === null) {
        setStatus('Dakika aralığını 00:00 biçiminde gir.');
        return;
      }
      if (endSec <= startSec) {
        setStatus('Bitiş süresi başlangıç süresinden büyük olmalıdır.');
        return;
      }
      if (state.duration && endSec > state.duration) {
        setStatus(`Bitiş süresi dosya süresini (${formatClock(state.duration)}) aşamaz.`);
        return;
      }
      payload.start = startSec;
      payload.end = endSec;
    }

    setBusy(true, 'Yükleniyor…');

    try {
      const initRes = await fetch('/api/upload/init', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({
          filename: state.file.name,
          size: state.file.size,
          mimeType: state.file.type || '',
        }),
      });
      const initData = await initRes.json().catch(() => ({}));
      if (!initRes.ok) {
        throw new Error(initData.error || 'Yükleme başlatılamadı.');
      }

      const { jobId } = initData;

      const totalSize = state.file.size;
      let offset = 0;
      while (offset < totalSize) {
        const end = Math.min(offset + CHUNK_SIZE, totalSize);
        const slice = state.file.slice(offset, end);
        const buf = await readBlobAsArrayBuffer(slice);
        await sendChunkWithRetry(jobId, buf);
        offset = end;
        const pct = Math.min(100, Math.round((offset / totalSize) * 100));
        setBusy(true, `Yükleniyor %${pct}…`);
      }

      setBusy(true, 'Hazırlanıyor…');
      const procRes = await fetch(`/api/upload/process/${encodeURIComponent(jobId)}`, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(payload),
      });
      const procData = await procRes.json().catch(() => ({}));
      if (!procRes.ok) {
        throw new Error(procData.error || 'Dosya işlenemedi.');
      }

      setBusy(true, 'İndiriliyor…');
      const downloadUrl = `/api/file/${encodeURIComponent(procData.jobId)}`;
      window.location.assign(downloadUrl);

      setTimeout(() => {
        setBusy(false, 'İndir');
      }, 1800);
    } catch (err) {
      setBusy(false, 'İndir');
      const msg = err && err.message && err.message !== 'Load failed'
        ? err.message
        : 'Dosya yüklenirken bağlantı hatası oluştu. Lütfen tekrar dene.';
      setStatus(msg);
    }
  });

  updateTotalDuration();
})();
