'use strict';

const express = require('express');
const path = require('path');
const fs = require('fs');
const fsp = fs.promises;
const os = require('os');
const crypto = require('crypto');
const { spawn, execFile } = require('child_process');
const ffmpegStatic = require('ffmpeg-static');

const app = express();
const PORT = parseInt(process.env.PORT || '8080', 10);
const HOST = process.env.K_SERVICE ? '0.0.0.0' : '127.0.0.1';

const LOCAL_YTDLP = path.join(__dirname, 'bin', 'yt-dlp');
const YT_DLP_BIN = fs.existsSync(LOCAL_YTDLP) ? LOCAL_YTDLP : 'yt-dlp';
const FFMPEG_BIN = ffmpegStatic && fs.existsSync(ffmpegStatic) ? ffmpegStatic : 'ffmpeg';
const FFMPEG_DIR = FFMPEG_BIN !== 'ffmpeg' ? path.dirname(FFMPEG_BIN) : null;

const MAX_REPEATS = 500;
const MAX_MP3_CLIP_SECONDS = 7200; // 2 saat
const MAX_MP4_CLIP_SECONDS = 1800; // 30 dk
const MAX_CONCURRENT_JOBS = 2;
const MP4_FASTSTART_LIMIT_BYTES = 120 * 1024 * 1024; // 120 MB
const JOB_TTL_MS = 4 * 60 * 1000; // 4 dk
const META_TTL_MS = 15 * 60 * 1000; // 15 dk

let activePrepareJobs = 0;
const jobs = new Map();
const metaCache = new Map();

app.use(express.json({ limit: '64kb' }));
app.use(express.static(path.join(__dirname, 'public'), {
  etag: true,
  maxAge: '5m',
}));

function extractYouTubeId(rawUrl) {
  if (!rawUrl || typeof rawUrl !== 'string') return null;
  const trimmed = rawUrl.trim();
  if (/^[A-Za-z0-9_-]{11}$/.test(trimmed)) return trimmed;

  let parsed;
  try {
    parsed = new URL(trimmed);
  } catch {
    try {
      parsed = new URL(`https://${trimmed}`);
    } catch {
      return null;
    }
  }

  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') return null;

  const host = parsed.hostname.toLowerCase().replace(/^www\./, '');
  let id = null;

  if (host === 'youtu.be') {
    id = parsed.pathname.split('/').filter(Boolean)[0] || null;
  } else if (host === 'youtube.com' || host === 'm.youtube.com' || host === 'music.youtube.com') {
    if (parsed.pathname === '/watch') {
      id = parsed.searchParams.get('v');
    } else {
      const parts = parsed.pathname.split('/').filter(Boolean);
      if (parts.length >= 2 && ['shorts', 'embed', 'live', 'v'].includes(parts[0])) {
        id = parts[1];
      }
    }
  } else {
    return null;
  }

  if (!id || !/^[A-Za-z0-9_-]{11}$/.test(id)) return null;
  return id;
}

function canonicalYouTubeUrl(videoId) {
  return `https://www.youtube.com/watch?v=${videoId}`;
}

function ytDlpEnv() {
  const cacheDir = path.join(os.tmpdir(), 'yt-dlp-cache');
  try {
    fs.mkdirSync(cacheDir, { recursive: true });
  } catch {
    // ignore
  }
  return {
    ...process.env,
    HOME: os.tmpdir(),
    XDG_CACHE_HOME: cacheDir,
  };
}

function baseYtDlpArgs() {
  const args = [
    '--no-playlist',
    '--no-warnings',
    '--no-check-certificates',
    '--cache-dir', path.join(os.tmpdir(), 'yt-dlp-cache'),
    '--js-runtimes', `node:${process.execPath}`,
  ];
  if (FFMPEG_DIR) {
    args.push('--ffmpeg-location', FFMPEG_DIR);
  }
  const cookiesPath = process.env.YT_COOKIES_FILE;
  if (cookiesPath && fs.existsSync(cookiesPath)) {
    args.push('--cookies', cookiesPath);
  }
  return args;
}

function runProcess(bin, args, opts = {}) {
  return new Promise((resolve, reject) => {
    const child = execFile(
      bin,
      args,
      {
        maxBuffer: 16 * 1024 * 1024,
        timeout: opts.timeout || 240000,
        env: opts.env || process.env,
        cwd: opts.cwd || os.tmpdir(),
      },
      (err, stdout, stderr) => {
        if (err) {
          err.stdout = stdout;
          err.stderr = stderr;
          return reject(err);
        }
        resolve({ stdout, stderr });
      }
    );
    if (opts.onChild) opts.onChild(child);
  });
}

function decodeHtmlEntities(str) {
  return str
    .replace(/\\u0026/g, '&')
    .replace(/&amp;/g, '&')
    .replace(/&quot;/g, '"')
    .replace(/&#39;/g, "'")
    .replace(/&lt;/g, '<')
    .replace(/&gt;/g, '>');
}

async function fetchFastMetadata(videoId) {
  const url = canonicalYouTubeUrl(videoId);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 7000);

  try {
    const [pageRes, oembedRes] = await Promise.allSettled([
      fetch(url, {
        signal: controller.signal,
        headers: {
          'User-Agent': 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36',
          'Accept-Language': 'en-US,en;q=0.9',
          'Cookie': 'SOCS=CAESEwgDEgk0ODE3Nzk3MjQaAmVuIAEaBgiA_LyaBg',
        },
      }),
      fetch(`https://www.youtube.com/oembed?url=${encodeURIComponent(url)}&format=json`, {
        signal: controller.signal,
      }),
    ]);

    let title = null;
    let duration = null;
    let isLive = false;

    if (oembedRes.status === 'fulfilled' && oembedRes.value.ok) {
      try {
        const data = await oembedRes.value.json();
        if (data && typeof data.title === 'string') {
          title = data.title.trim();
        }
      } catch {
        // ignore
      }
    }

    if (pageRes.status === 'fulfilled' && pageRes.value.ok) {
      const html = await pageRes.value.text();
      const lenMatch = html.match(/"lengthSeconds":"(\d+)"/);
      if (lenMatch) {
        duration = parseInt(lenMatch[1], 10);
      } else {
        const approxMatch = html.match(/"approxDurationMs":"(\d+)"/);
        if (approxMatch) {
          duration = Math.round(parseInt(approxMatch[1], 10) / 1000);
        }
      }

      if (/"isLiveContent":true/.test(html) && /"isLive":true/.test(html)) {
        isLive = true;
      }

      if (!title) {
        const titleMatch = html.match(/"title":"((?:[^"\\]|\\.)+)"/);
        if (titleMatch) {
          try {
            title = JSON.parse(`"${titleMatch[1]}"`);
          } catch {
            title = decodeHtmlEntities(titleMatch[1]);
          }
        }
      }
    }

    if (duration && duration > 0) {
      return { id: videoId, title: title || `YouTube (${videoId})`, duration, isLive };
    }
    return null;
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

async function fetchMetadataViaYtDlp(videoId) {
  const url = canonicalYouTubeUrl(videoId);
  const args = [
    ...baseYtDlpArgs(),
    '--dump-single-json',
    '--skip-download',
    url,
  ];
  const { stdout } = await runProcess(YT_DLP_BIN, args, {
    timeout: 30000,
    env: ytDlpEnv(),
  });
  const info = JSON.parse(stdout);
  return {
    id: videoId,
    title: info.title || `YouTube (${videoId})`,
    duration: Math.round(Number(info.duration) || 0),
    isLive: Boolean(info.is_live),
  };
}

async function getVideoMetadata(videoId) {
  const cached = metaCache.get(videoId);
  if (cached && Date.now() - cached.ts < META_TTL_MS) {
    return cached.data;
  }

  let data = await fetchFastMetadata(videoId);
  if (!data || !data.duration) {
    data = await fetchMetadataViaYtDlp(videoId);
  }

  if (metaCache.size >= 200) {
    const oldestKey = metaCache.keys().next().value;
    metaCache.delete(oldestKey);
  }
  metaCache.set(videoId, { ts: Date.now(), data });
  return data;
}

function classifyError(err) {
  const text = `${err?.stderr || ''}\n${err?.message || ''}`.toLowerCase();
  if (
    text.includes('sign in to confirm') ||
    text.includes('not a bot') ||
    text.includes('http error 403') ||
    text.includes('403: forbidden')
  ) {
    return 'YouTube bu sunucu IP adresinden indirmeyi geçici olarak kısıtladı. Farklı bir video deneyebilir veya bilgisayarındaki yerel yedek aracı (ytloop.py) kullanabilirsin.';
  }
  if (text.includes('private video') || text.includes('video unavailable') || text.includes('this video is not available')) {
    return 'Video gizli, silinmiş veya erişilemiyor.';
  }
  if (text.includes('age') && text.includes('sign in')) {
    return 'Bu video yaş kısıtlamalı olduğu için doğrudan indirilemiyor.';
  }
  if (text.includes('timed out') || text.includes('etimedout')) {
    return 'İşlem zaman aşımına uğradı. Daha kısa bir aralık deneyebilirsin.';
  }
  return 'Video işlenirken bir hata oluştu. Bağlantıyı kontrol edip tekrar dene.';
}

function sanitizeFilename(title, repeats, ext) {
  const base = (title || 'youtube')
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .replace(/[^\w\s-]/g, '')
    .trim()
    .replace(/\s+/g, '-')
    .slice(0, 60) || 'youtube';
  const suffix = repeats > 1 ? `-${repeats}x` : '';
  return `${base}${suffix}.${ext}`;
}

async function cleanupJob(jobId) {
  const job = jobs.get(jobId);
  if (!job) return;
  jobs.delete(jobId);
  if (job.timer) clearTimeout(job.timer);
  try {
    await fsp.rm(job.dir, { recursive: true, force: true });
  } catch {
    // ignore
  }
}

async function findDownloadedFile(dir, prefix) {
  const entries = await fsp.readdir(dir);
  const match = entries.find((f) => f.startsWith(prefix) && !f.endsWith('.part') && !f.endsWith('.ytdl'));
  return match ? path.join(dir, match) : null;
}

async function prepareClip({ videoId, mode, startSec, endSec, format, dir }) {
  const url = canonicalYouTubeUrl(videoId);
  const rawTemplate = path.join(dir, 'raw.%(ext)s');
  const clipPath = path.join(dir, format === 'mp3' ? 'clip.mp3' : 'clip.mp4');
  const isRange = mode === 'range';
  const clipDuration = isRange ? endSec - startSec : null;

  const dlArgs = [...baseYtDlpArgs(), '-o', rawTemplate];

  if (format === 'mp3') {
    dlArgs.push('-f', 'bestaudio[ext=m4a]/bestaudio/best');
  } else {
    dlArgs.push(
      '-f',
      'bv[vcodec^=avc1][height<=720]+ba[acodec^=mp4a]/b[ext=mp4][height<=720]/bv[height<=720]+ba/b',
      '--merge-output-format',
      'mp4'
    );
  }

  dlArgs.push(url);

  await runProcess(YT_DLP_BIN, dlArgs, {
    timeout: 210000,
    env: ytDlpEnv(),
    cwd: dir,
  });

  const rawFile = await findDownloadedFile(dir, 'raw.');
  if (!rawFile) {
    throw new Error('İndirilen medya dosyası bulunamadı.');
  }

  if (format === 'mp3') {
    const bitrate = clipDuration && clipDuration > 900 ? '128k' : '192k';
    const ffArgs = ['-hide_banner', '-loglevel', 'error', '-y'];
    if (isRange && clipDuration > 0) {
      ffArgs.push('-ss', String(startSec), '-t', String(clipDuration));
    }
    ffArgs.push(
      '-i', rawFile,
      '-vn',
      '-c:a', 'libmp3lame',
      '-b:a', bitrate,
      '-ar', '44100',
      '-ac', '2',
      clipPath
    );
    await runProcess(FFMPEG_BIN, ffArgs, { timeout: 180000, cwd: dir });
  } else if (isRange && clipDuration > 0) {
    // Frame-accurate trim with clean H.264/AAC for seamless lossless looping
    const ffArgs = [
      '-hide_banner',
      '-loglevel', 'error',
      '-y',
      '-ss', String(startSec),
      '-i', rawFile,
      '-t', String(clipDuration),
      '-map', '0:v:0',
      '-map', '0:a:0?',
      '-c:v', 'libx264',
      '-preset', 'veryfast',
      '-crf', '23',
      '-pix_fmt', 'yuv420p',
      '-c:a', 'aac',
      '-b:a', '128k',
      '-movflags', '+faststart',
      clipPath,
    ];
    await runProcess(FFMPEG_BIN, ffArgs, { timeout: 210000, cwd: dir });
  } else {
    // Full video: fast remux first, transcode only if codecs are incompatible with MP4
    const ffArgs = [
      '-hide_banner',
      '-loglevel', 'error',
      '-y',
      '-i', rawFile,
      '-map', '0:v:0',
      '-map', '0:a:0?',
      '-c', 'copy',
      '-movflags', '+faststart',
      clipPath,
    ];
    try {
      await runProcess(FFMPEG_BIN, ffArgs, { timeout: 120000, cwd: dir });
    } catch {
      const fallbackArgs = [
        '-hide_banner',
        '-loglevel', 'error',
        '-y',
        '-i', rawFile,
        '-map', '0:v:0',
        '-map', '0:a:0?',
        '-c:v', 'libx264',
        '-preset', 'veryfast',
        '-crf', '23',
        '-pix_fmt', 'yuv420p',
        '-c:a', 'aac',
        '-b:a', '128k',
        '-movflags', '+faststart',
        clipPath,
      ];
      await runProcess(FFMPEG_BIN, fallbackArgs, { timeout: 210000, cwd: dir });
    }
  }

  // Delete raw source immediately to save /tmp memory
  try {
    await fsp.rm(rawFile, { force: true });
  } catch {
    // ignore
  }

  const stat = await fsp.stat(clipPath);
  if (!stat.size) {
    throw new Error('Oluşturulan medya dosyası boş.');
  }

  return { clipPath, clipSize: stat.size };
}

app.get('/health', (_req, res) => {
  res.json({ ok: true });
});

async function fetchOembedTitle(videoId) {
  const url = canonicalYouTubeUrl(videoId);
  const controller = new AbortController();
  const timer = setTimeout(() => controller.abort(), 5000);
  try {
    const res = await fetch(`https://www.youtube.com/oembed?url=${encodeURIComponent(url)}&format=json`, {
      signal: controller.signal,
    });
    if (!res.ok) return null;
    const data = await res.json();
    return data && typeof data.title === 'string' ? data.title.trim() : null;
  } catch {
    return null;
  } finally {
    clearTimeout(timer);
  }
}

app.get('/api/info', async (req, res) => {
  const videoId = extractYouTubeId(req.query.url);
  if (!videoId) {
    return res.status(400).json({ error: 'Geçerli bir YouTube bağlantısı gir.' });
  }

  try {
    const info = await getVideoMetadata(videoId);
    if (info.isLive || !info.duration) {
      return res.status(400).json({ error: 'Canlı yayınlar veya süresi belirsiz videolar desteklenmiyor.' });
    }
    return res.json({
      id: info.id,
      title: info.title,
      duration: info.duration,
    });
  } catch (err) {
    const title = await fetchOembedTitle(videoId);
    if (title) {
      return res.json({
        id: videoId,
        title,
        duration: null,
      });
    }
    return res.status(502).json({ error: classifyError(err) });
  }
});

app.post('/api/prepare', async (req, res) => {
  const { url, mode = 'full', start, end, repeats = 1, format = 'mp3' } = req.body || {};

  const videoId = extractYouTubeId(url);
  if (!videoId) {
    return res.status(400).json({ error: 'Geçerli bir YouTube bağlantısı gir.' });
  }

  if (mode !== 'full' && mode !== 'range') {
    return res.status(400).json({ error: 'Geçersiz süre seçimi.' });
  }

  if (format !== 'mp3' && format !== 'mp4') {
    return res.status(400).json({ error: 'Format yalnızca MP3 veya MP4 olabilir.' });
  }

  const repeatCount = Number(repeats);
  if (!Number.isInteger(repeatCount) || repeatCount < 1 || repeatCount > MAX_REPEATS) {
    return res.status(400).json({ error: `Tekrar sayısı 1 ile ${MAX_REPEATS} arasında tam sayı olmalıdır.` });
  }

  let startSec = 0;
  let endSec = null;

  if (mode === 'range') {
    startSec = Number(start);
    endSec = Number(end);
    if (!Number.isFinite(startSec) || !Number.isFinite(endSec) || startSec < 0 || endSec <= startSec) {
      return res.status(400).json({ error: 'Bitiş süresi başlangıç süresinden büyük olmalıdır.' });
    }
  }

  if (activePrepareJobs >= MAX_CONCURRENT_JOBS) {
    return res.status(429).json({ error: 'Şu anda başka bir indirme işleniyor. Birkaç saniye sonra tekrar dene.' });
  }

  activePrepareJobs += 1;
  const jobId = crypto.randomBytes(12).toString('hex');
  const dir = path.join(os.tmpdir(), `ytloop-${jobId}`);

  try {
    await fsp.mkdir(dir, { recursive: true });

    let meta = null;
    try {
      meta = await getVideoMetadata(videoId);
    } catch {
      // Metadata lookup may still fail if page rate-limited; proceed if range given or let yt-dlp fail cleanly
    }

    if (meta && meta.isLive) {
      throw new Error('Canlı yayınlar desteklenmiyor.');
    }

    const effectiveClipSec = mode === 'range'
      ? (endSec - startSec)
      : (meta?.duration || 0);

    if (meta && mode === 'range' && endSec > meta.duration + 1) {
      endSec = meta.duration;
      if (endSec <= startSec) {
        return res.status(400).json({ error: 'Seçilen aralık video süresini aşıyor.' });
      }
    }

    const maxClip = format === 'mp3' ? MAX_MP3_CLIP_SECONDS : MAX_MP4_CLIP_SECONDS;
    if (effectiveClipSec > maxClip) {
      const mins = Math.floor(maxClip / 60);
      return res.status(400).json({
        error: `${format.toUpperCase()} için tek kesit en fazla ${mins} dakika olabilir.`,
      });
    }

    const { clipPath, clipSize } = await prepareClip({
      videoId,
      mode,
      startSec,
      endSec,
      format,
      dir,
    });

    const filename = sanitizeFilename(meta?.title || videoId, repeatCount, format);
    const timer = setTimeout(() => cleanupJob(jobId), JOB_TTL_MS);

    jobs.set(jobId, {
      dir,
      clipPath,
      clipSize,
      repeats: repeatCount,
      format,
      filename,
      timer,
      consumed: false,
    });

    return res.json({
      jobId,
      filename,
    });
  } catch (err) {
    console.error('[prepare error]', err?.message || err, err?.stderr ? String(err.stderr).slice(0, 600) : '');
    try {
      await fsp.rm(dir, { recursive: true, force: true });
    } catch {
      // ignore
    }
    const msg = err?.message === 'Canlı yayınlar desteklenmiyor.'
      ? err.message
      : classifyError(err);
    return res.status(502).json({ error: msg });
  } finally {
    activePrepareJobs = Math.max(0, activePrepareJobs - 1);
  }
});

app.get('/api/file/:jobId', async (req, res) => {
  const { jobId } = req.params;
  if (!/^[a-f0-9]{24}$/.test(jobId)) {
    return res.status(400).send('Geçersiz istek.');
  }

  const job = jobs.get(jobId);
  if (!job || job.consumed) {
    return res.status(404).send('İndirme bağlantısının süresi doldu. Lütfen tekrar oluşturun.');
  }
  job.consumed = true;

  const { dir, clipPath, clipSize, repeats, format, filename } = job;
  const contentType = format === 'mp3' ? 'audio/mpeg' : 'video/mp4';
  const encodedFilename = encodeURIComponent(filename);

  res.setHeader('Content-Type', contentType);
  res.setHeader('Content-Disposition', `attachment; filename="${filename}"; filename*=UTF-8''${encodedFilename}`);
  res.setHeader('Cache-Control', 'no-store');

  const finishCleanup = () => {
    cleanupJob(jobId);
  };

  try {
    if (repeats === 1) {
      res.setHeader('Content-Length', String(clipSize));
      const readStream = fs.createReadStream(clipPath);
      readStream.on('error', () => {
        if (!res.headersSent) res.status(500).end();
        else res.end();
        finishCleanup();
      });
      res.on('close', finishCleanup);
      res.on('finish', finishCleanup);
      readStream.pipe(res);
      return;
    }

    const listPath = path.join(dir, 'list.txt');
    const clipBasename = path.basename(clipPath);
    const listContent = Array.from({ length: repeats }, () => `file '${clipBasename}'`).join('\n') + '\n';
    await fsp.writeFile(listPath, listContent, 'utf8');

    if (format === 'mp3') {
      // Lossless MP3 stream concat directly to HTTP response (zero extra /tmp memory)
      const ff = spawn(
        FFMPEG_BIN,
        [
          '-hide_banner',
          '-loglevel', 'error',
          '-f', 'concat',
          '-safe', '0',
          '-i', listPath,
          '-c', 'copy',
          '-f', 'mp3',
          'pipe:1',
        ],
        { cwd: dir }
      );

      res.on('close', () => {
        try { ff.kill('SIGKILL'); } catch { /* ignore */ }
        finishCleanup();
      });

      ff.stdout.pipe(res);
      ff.on('error', () => {
        if (!res.headersSent) res.status(500).end();
        else res.end();
        finishCleanup();
      });
      ff.on('close', () => {
        finishCleanup();
      });
      return;
    }

    // MP4 looping
    const estimatedTotal = clipSize * repeats;
    if (estimatedTotal <= MP4_FASTSTART_LIMIT_BYTES) {
      const outPath = path.join(dir, 'out.mp4');
      await runProcess(
        FFMPEG_BIN,
        [
          '-hide_banner',
          '-loglevel', 'error',
          '-y',
          '-f', 'concat',
          '-safe', '0',
          '-i', listPath,
          '-c', 'copy',
          '-movflags', '+faststart',
          outPath,
        ],
        { cwd: dir, timeout: 180000 }
      );
      const outStat = await fsp.stat(outPath);
      res.setHeader('Content-Length', String(outStat.size));
      const readStream = fs.createReadStream(outPath);
      readStream.on('error', () => {
        if (!res.headersSent) res.status(500).end();
        else res.end();
        finishCleanup();
      });
      res.on('close', finishCleanup);
      res.on('finish', finishCleanup);
      readStream.pipe(res);
    } else {
      // Large MP4: stream fragmented MP4 directly without blowing /tmp RAM
      const ff = spawn(
        FFMPEG_BIN,
        [
          '-hide_banner',
          '-loglevel', 'error',
          '-f', 'concat',
          '-safe', '0',
          '-i', listPath,
          '-c', 'copy',
          '-movflags', 'frag_keyframe+empty_moov+default_base_moof',
          '-f', 'mp4',
          'pipe:1',
        ],
        { cwd: dir }
      );

      res.on('close', () => {
        try { ff.kill('SIGKILL'); } catch { /* ignore */ }
        finishCleanup();
      });

      ff.stdout.pipe(res);
      ff.on('error', () => {
        if (!res.headersSent) res.status(500).end();
        else res.end();
        finishCleanup();
      });
      ff.on('close', () => {
        finishCleanup();
      });
    }
  } catch {
    finishCleanup();
    if (!res.headersSent) {
      res.status(500).send('Dosya hazırlanırken hata oluştu.');
    } else {
      res.end();
    }
  }
});

app.listen(PORT, HOST, () => {
  console.log(`Server listening on http://localhost:${PORT}`);
});
