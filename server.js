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

const FFMPEG_BIN = ffmpegStatic && fs.existsSync(ffmpegStatic) ? ffmpegStatic : 'ffmpeg';

const MAX_UPLOAD_BYTES = 180 * 1024 * 1024; // 180 MiB
const MAX_CHUNK_BYTES = 8 * 1024 * 1024; // 8 MiB per chunk
const MAX_REPEATS = 500;
const MAX_CONCURRENT_JOBS = 2;
const MP4_FASTSTART_LIMIT_BYTES = 120 * 1024 * 1024; // 120 MiB
const JOB_TTL_MS = 6 * 60 * 1000; // 6 dk

const ALLOWED_EXTS = new Set([
  'mp3', 'mp4', 'm4a', 'opus', 'wav', 'webm', 'ogg', 'oga', 'aac', 'flac', 'wma', 'amr',
  'mov', 'mkv', 'm4v', '3gp', 'ts', 'avi',
]);

let activeProcessJobs = 0;
const jobs = new Map();

app.use(express.static(path.join(__dirname, 'public'), {
  etag: true,
  maxAge: '5m',
}));

function runProcess(bin, args, opts = {}) {
  return new Promise((resolve, reject) => {
    execFile(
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
  });
}

function getSafeExtension(filename) {
  const rawExt = path.extname(String(filename || '')).toLowerCase().replace(/^\./, '');
  return ALLOWED_EXTS.has(rawExt) ? rawExt : 'bin';
}

function sanitizeFilename(origName, repeats, ext) {
  const stem = path.basename(String(origName || 'medya'), path.extname(String(origName || '')));
  const base = stem
    .normalize('NFKD')
    .replace(/[\u0300-\u036f]/g, '')
    .replace(/[^\w\s-]/g, '')
    .trim()
    .replace(/\s+/g, '-')
    .slice(0, 60) || 'medya';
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

function resetJobTimer(jobId) {
  const job = jobs.get(jobId);
  if (!job) return;
  if (job.timer) clearTimeout(job.timer);
  job.timer = setTimeout(() => cleanupJob(jobId), JOB_TTL_MS);
}

app.get('/health', (_req, res) => {
  res.json({ ok: true });
});

app.get(['/favicon.ico', '/apple-touch-icon.png', '/apple-touch-icon-precomposed.png'], (_req, res) => {
  res.status(204).end();
});

const DOWNLOAD_GRACE_MS = 90 * 1000; // 90 sn (iOS Safari indirme yöneticisi yeniden isteği için)

async function cleanupCompletedJobs() {
  const now = Date.now();
  for (const [id, job] of jobs.entries()) {
    if (job.firstDownloadAt && now - job.firstDownloadAt > 30 * 1000) {
      await cleanupJob(id);
    }
  }
}

app.post('/api/upload/init', express.json({ limit: '32kb' }), async (req, res) => {
  await cleanupCompletedJobs();

  const { filename, size } = req.body || {};
  const fileSize = Number(size);

  if (!filename || typeof filename !== 'string') {
    return res.status(400).json({ error: 'Geçerli bir dosya seç.' });
  }
  if (!Number.isFinite(fileSize) || fileSize <= 0) {
    return res.status(400).json({ error: 'Seçilen dosya boş görünüyor.' });
  }
  if (fileSize > MAX_UPLOAD_BYTES) {
    return res.status(413).json({
      error: `Dosya en fazla ${Math.round(MAX_UPLOAD_BYTES / (1024 * 1024))} MB olabilir.`,
    });
  }

  const jobId = crypto.randomBytes(12).toString('hex');
  const dir = path.join(os.tmpdir(), `ytloop-${jobId}`);
  const ext = getSafeExtension(filename);
  const rawPath = path.join(dir, `raw.${ext}`);

  try {
    await fsp.mkdir(dir, { recursive: true });
    await fsp.writeFile(rawPath, Buffer.alloc(0));

    const timer = setTimeout(() => cleanupJob(jobId), JOB_TTL_MS);
    jobs.set(jobId, {
      stage: 'uploading',
      dir,
      rawPath,
      ext,
      origName: filename.slice(0, 200),
      expectedSize: fileSize,
      receivedBytes: 0,
      clipPath: null,
      clipSize: 0,
      outPath: null,
      buildPromise: null,
      firstDownloadAt: null,
      repeats: 1,
      format: 'mp3',
      outFilename: null,
      timer,
    });

    return res.json({ jobId });
  } catch (err) {
    console.error('[upload/init error]', err?.message || err);
    try {
      await fsp.rm(dir, { recursive: true, force: true });
    } catch {
      // ignore
    }
    return res.status(500).json({ error: 'Yükleme başlatılamadı.' });
  }
});

app.post(
  '/api/upload/chunk/:jobId',
  express.raw({ type: 'application/octet-stream', limit: MAX_CHUNK_BYTES }),
  async (req, res) => {
    const { jobId } = req.params;
    if (!/^[a-f0-9]{24}$/.test(jobId)) {
      return res.status(400).json({ error: 'Geçersiz istek.' });
    }

    const job = jobs.get(jobId);
    if (!job || job.stage !== 'uploading') {
      return res.status(404).json({ error: 'Yükleme oturumu bulunamadı. Lütfen tekrar dene.' });
    }

    const chunk = req.body;
    if (!Buffer.isBuffer(chunk) || chunk.length === 0) {
      return res.status(400).json({ error: 'Boş veri parçası alındı.' });
    }

    if (job.receivedBytes + chunk.length > MAX_UPLOAD_BYTES) {
      await cleanupJob(jobId);
      return res.status(413).json({ error: 'Dosya boyut sınırı aşıldı.' });
    }

    try {
      await fsp.appendFile(job.rawPath, chunk);
      job.receivedBytes += chunk.length;
      resetJobTimer(jobId);
      return res.json({ received: job.receivedBytes });
    } catch (err) {
      console.error('[upload/chunk error]', err?.message || err);
      await cleanupJob(jobId);
      return res.status(500).json({ error: 'Dosya yüklenirken hata oluştu.' });
    }
  }
);

app.post('/api/upload/process/:jobId', express.json({ limit: '32kb' }), async (req, res) => {
  const { jobId } = req.params;
  if (!/^[a-f0-9]{24}$/.test(jobId)) {
    return res.status(400).json({ error: 'Geçersiz istek.' });
  }

  const job = jobs.get(jobId);
  if (!job || job.stage !== 'uploading') {
    return res.status(404).json({ error: 'Yükleme oturumu bulunamadı. Lütfen tekrar dene.' });
  }

  const { mode = 'full', start, end, repeats = 1, format = 'mp3' } = req.body || {};

  if (mode !== 'full' && mode !== 'range') {
    await cleanupJob(jobId);
    return res.status(400).json({ error: 'Geçersiz süre seçimi.' });
  }

  if (format !== 'mp3' && format !== 'mp4') {
    await cleanupJob(jobId);
    return res.status(400).json({ error: 'Format yalnızca MP3 veya MP4 olabilir.' });
  }

  const repeatCount = Number(repeats);
  if (!Number.isInteger(repeatCount) || repeatCount < 1 || repeatCount > MAX_REPEATS) {
    await cleanupJob(jobId);
    return res.status(400).json({ error: `Tekrar sayısı 1 ile ${MAX_REPEATS} arasında tam sayı olmalıdır.` });
  }

  let startSec = 0;
  let endSec = null;
  let clipDuration = null;
  const isRange = mode === 'range';

  if (isRange) {
    startSec = Number(start);
    endSec = Number(end);
    if (!Number.isFinite(startSec) || !Number.isFinite(endSec) || startSec < 0 || endSec <= startSec) {
      await cleanupJob(jobId);
      return res.status(400).json({ error: 'Bitiş süresi başlangıç süresinden büyük olmalıdır.' });
    }
    clipDuration = endSec - startSec;
  }

  if (activeProcessJobs >= MAX_CONCURRENT_JOBS) {
    await cleanupJob(jobId);
    return res.status(429).json({ error: 'Şu anda başka bir dosya işleniyor. Birkaç saniye sonra tekrar dene.' });
  }

  job.stage = 'processing';
  activeProcessJobs += 1;
  resetJobTimer(jobId);

  const clipPath = path.join(job.dir, format === 'mp3' ? 'clip.mp3' : 'clip.mp4');

  try {
    if (format === 'mp3') {
      let fastCopied = false;
      if (!isRange && job.ext === 'mp3') {
        try {
          await runProcess(
            FFMPEG_BIN,
            ['-hide_banner', '-loglevel', 'error', '-y', '-i', job.rawPath, '-vn', '-c:a', 'copy', clipPath],
            { timeout: 60000, cwd: job.dir }
          );
          const s = await fsp.stat(clipPath);
          if (s.size > 0) fastCopied = true;
        } catch {
          fastCopied = false;
        }
      }

      if (!fastCopied) {
        const isLongAudio = (clipDuration && clipDuration > 900) || (!isRange && job.receivedBytes > 12 * 1024 * 1024);
        const bitrate = isLongAudio ? '128k' : '192k';
        const ffArgs = ['-hide_banner', '-loglevel', 'error', '-y'];
        if (isRange && clipDuration > 0) {
          ffArgs.push('-ss', String(startSec), '-t', String(clipDuration));
        }
        ffArgs.push(
          '-i', job.rawPath,
          '-vn',
          '-c:a', 'libmp3lame',
          '-b:a', bitrate,
          '-ar', '44100',
          '-ac', '2',
          clipPath
        );
        await runProcess(FFMPEG_BIN, ffArgs, { timeout: 210000, cwd: job.dir });
      }
    } else if (isRange && clipDuration > 0) {
      await runProcess(
        FFMPEG_BIN,
        [
          '-hide_banner',
          '-loglevel', 'error',
          '-y',
          '-ss', String(startSec),
          '-i', job.rawPath,
          '-t', String(clipDuration),
          '-map', '0:v:0',
          '-map', '0:a:0?',
          '-c:v', 'libx264',
          '-preset', 'ultrafast',
          '-crf', '23',
          '-pix_fmt', 'yuv420p',
          '-c:a', 'aac',
          '-b:a', '128k',
          '-movflags', '+faststart',
          clipPath,
        ],
        { timeout: 240000, cwd: job.dir }
      );
    } else {
      try {
        await runProcess(
          FFMPEG_BIN,
          [
            '-hide_banner',
            '-loglevel', 'error',
            '-y',
            '-i', job.rawPath,
            '-map', '0:v:0',
            '-map', '0:a:0?',
            '-c', 'copy',
            '-movflags', '+faststart',
            clipPath,
          ],
          { timeout: 120000, cwd: job.dir }
        );
      } catch {
        await runProcess(
          FFMPEG_BIN,
          [
            '-hide_banner',
            '-loglevel', 'error',
            '-y',
            '-i', job.rawPath,
            '-map', '0:v:0',
            '-map', '0:a:0?',
            '-c:v', 'libx264',
            '-preset', 'ultrafast',
            '-crf', '23',
            '-pix_fmt', 'yuv420p',
            '-c:a', 'aac',
            '-b:a', '128k',
            '-movflags', '+faststart',
            clipPath,
          ],
          { timeout: 240000, cwd: job.dir }
        );
      }
    }

    // Free /tmp RAM immediately after trim/normalize
    try {
      await fsp.rm(job.rawPath, { force: true });
    } catch {
      // ignore
    }

    const stat = await fsp.stat(clipPath);
    if (!stat.size) {
      throw new Error('EMPTY_OUTPUT');
    }

    job.stage = 'ready';
    job.clipPath = clipPath;
    job.clipSize = stat.size;
    job.repeats = repeatCount;
    job.format = format;
    job.outFilename = sanitizeFilename(job.origName, repeatCount, format);
    resetJobTimer(jobId);

    return res.json({
      jobId,
      filename: job.outFilename,
    });
  } catch (err) {
    const stderr = String(err?.stderr || '').toLowerCase();
    console.error('[upload/process error]', err?.message || err, stderr.slice(0, 500));
    await cleanupJob(jobId);

    if (format === 'mp4' && (stderr.includes('matches no streams') || stderr.includes('does not contain any stream'))) {
      return res.status(400).json({ error: 'Bu dosya yalnızca ses içeriyor. MP3 formatını seç.' });
    }
    return res.status(422).json({ error: 'Dosya işlenemedi. Geçerli bir ses veya video dosyası seçtiğinden emin ol.' });
  } finally {
    activeProcessJobs = Math.max(0, activeProcessJobs - 1);
  }
});

function ensureBufferedOutput(job) {
  if (job.outPath) return Promise.resolve(job.outPath);
  if (job.buildPromise) return job.buildPromise;

  job.buildPromise = (async () => {
    const { dir, clipPath, repeats, format } = job;
    const listPath = path.join(dir, 'list.txt');
    const clipBasename = path.basename(clipPath);
    const listContent = Array.from({ length: repeats }, () => `file '${clipBasename}'`).join('\n') + '\n';
    await fsp.writeFile(listPath, listContent, 'utf8');

    const outPath = path.join(dir, format === 'mp3' ? 'out.mp3' : 'out.mp4');
    const args = [
      '-hide_banner',
      '-loglevel', 'error',
      '-y',
      '-f', 'concat',
      '-safe', '0',
      '-i', listPath,
      '-c', 'copy',
    ];
    if (format === 'mp4') {
      args.push('-movflags', '+faststart');
    }
    args.push(outPath);

    await runProcess(FFMPEG_BIN, args, { cwd: dir, timeout: 180000 });
    job.outPath = outPath;
    // Free intermediate clip now that concatenated output is ready
    try {
      await fsp.rm(clipPath, { force: true });
    } catch {
      // ignore
    }
    return outPath;
  })();

  return job.buildPromise;
}

app.get('/api/file/:jobId', async (req, res) => {
  const { jobId } = req.params;
  if (!/^[a-f0-9]{24}$/.test(jobId)) {
    return res.status(400).send('Geçersiz istek.');
  }

  const job = jobs.get(jobId);
  if (!job || job.stage !== 'ready') {
    return res.status(404).send('İndirme bağlantısının süresi doldu. Lütfen tekrar oluşturun.');
  }

  if (!job.firstDownloadAt) {
    job.firstDownloadAt = Date.now();
    if (job.timer) clearTimeout(job.timer);
    job.timer = setTimeout(() => cleanupJob(jobId), DOWNLOAD_GRACE_MS);
  }

  const { dir, clipPath, clipSize, repeats, format, outFilename } = job;
  const contentType = format === 'mp3' ? 'audio/mpeg' : 'video/mp4';
  const encodedFilename = encodeURIComponent(outFilename);

  res.setHeader('Content-Type', contentType);
  res.setHeader('Content-Disposition', `attachment; filename="${outFilename}"; filename*=UTF-8''${encodedFilename}`);
  res.setHeader('Cache-Control', 'no-store');

  try {
    const estimatedTotal = clipSize * repeats;

    const sendBuffered = (filePath) => {
      res.sendFile(filePath, { cacheControl: false }, (err) => {
        if (err && !res.headersSent) {
          res.status(err.statusCode || 500).end();
        }
      });
    };

    if (repeats === 1) {
      return sendBuffered(clipPath);
    }

    if (estimatedTotal <= MP4_FASTSTART_LIMIT_BYTES) {
      const outPath = await ensureBufferedOutput(job);
      return sendBuffered(outPath);
    }

    if (req.method === 'HEAD') {
      return res.status(200).end();
    }

    const listPath = path.join(dir, 'list.txt');
    const clipBasename = path.basename(clipPath);
    const listContent = Array.from({ length: repeats }, () => `file '${clipBasename}'`).join('\n') + '\n';
    await fsp.writeFile(listPath, listContent, 'utf8');

    const ffArgs = [
      '-hide_banner',
      '-loglevel', 'error',
      '-f', 'concat',
      '-safe', '0',
      '-i', listPath,
      '-c', 'copy',
    ];
    if (format === 'mp4') {
      ffArgs.push('-movflags', 'frag_keyframe+empty_moov+default_base_moof', '-f', 'mp4', 'pipe:1');
    } else {
      ffArgs.push('-f', 'mp3', 'pipe:1');
    }

    const ff = spawn(FFMPEG_BIN, ffArgs, { cwd: dir });

    res.on('close', () => {
      try { ff.kill('SIGKILL'); } catch { /* ignore */ }
    });

    ff.stdout.pipe(res);
    ff.on('error', () => {
      if (!res.headersSent) res.status(500).end();
      else res.end();
    });
  } catch (err) {
    console.error('[file download error]', err?.message || err);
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
