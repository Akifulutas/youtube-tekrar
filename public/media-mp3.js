'use strict';

(() => {
  const BITRATES_V1_L3 = [0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0];
  const BITRATES_V2_L3 = [0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0];
  const SAMPLERATES = {
    3: [44100, 48000, 32000], // MPEG-1
    2: [22050, 24000, 16000], // MPEG-2
    0: [11025, 12000, 8000],  // MPEG-2.5
  };

  async function readSlice(blob, start, end) {
    const slice = blob.slice(start, end);
    if (typeof slice.arrayBuffer === 'function') {
      return new Uint8Array(await slice.arrayBuffer());
    }
    return new Uint8Array(await new Promise((resolve, reject) => {
      const reader = new FileReader();
      reader.onload = () => resolve(reader.result);
      reader.onerror = () => reject(new Error('Dosya okunamadı.'));
      reader.readAsArrayBuffer(slice);
    }));
  }

  function parseFrameHeader(bytes, offset) {
    if (offset + 4 > bytes.length) return null;
    const b0 = bytes[offset];
    const b1 = bytes[offset + 1];
    const b2 = bytes[offset + 2];
    const b3 = bytes[offset + 3];

    if (b0 !== 0xff || (b1 & 0xe0) !== 0xe0) return null;
    const versionBits = (b1 >> 3) & 0x03;
    if (versionBits === 1) return null;
    const layerBits = (b1 >> 1) & 0x03;
    if (layerBits !== 1) return null; // Layer III only

    const bitrateIdx = (b2 >> 4) & 0x0f;
    if (bitrateIdx === 0 || bitrateIdx === 15) return null;
    const srIdx = (b2 >> 2) & 0x03;
    if (srIdx === 3) return null;

    const padding = (b2 >> 1) & 0x01;
    const channelMode = (b3 >> 6) & 0x03;

    const isMpeg1 = versionBits === 3;
    const bitrateKbps = isMpeg1 ? BITRATES_V1_L3[bitrateIdx] : BITRATES_V2_L3[bitrateIdx];
    const sampleRate = SAMPLERATES[versionBits][srIdx];
    const samplesPerFrame = isMpeg1 ? 1152 : 576;
    const frameSize = Math.floor(((isMpeg1 ? 144 : 72) * (bitrateKbps * 1000)) / sampleRate) + padding;
    if (frameSize < 21) return null;

    const sideInfoSize = isMpeg1
      ? (channelMode === 3 ? 17 : 32)
      : (channelMode === 3 ? 9 : 17);

    return {
      versionBits,
      isMpeg1,
      bitrateKbps,
      bitrateIdx,
      sampleRate,
      srIdx,
      padding,
      channelMode,
      samplesPerFrame,
      frameSize,
      sideInfoSize,
      duration: samplesPerFrame / sampleRate,
    };
  }

  function isXingOrVbriFrame(bytes, offset, header) {
    const tagOff = offset + 4 + header.sideInfoSize;
    if (tagOff + 4 <= bytes.length) {
      const tag =
        String.fromCharCode(bytes[tagOff], bytes[tagOff + 1], bytes[tagOff + 2], bytes[tagOff + 3]);
      if (tag === 'Xing' || tag === 'Info') return true;
    }
    const vbriOff = offset + 4 + 32;
    if (vbriOff + 4 <= bytes.length) {
      const tag =
        String.fromCharCode(bytes[vbriOff], bytes[vbriOff + 1], bytes[vbriOff + 2], bytes[vbriOff + 3]);
      if (tag === 'VBRI') return true;
    }
    return false;
  }

  function buildXingFrame(refHeader, totalFrames, totalAudioBytes) {
    // Pick a clean CBR bitrate slot large enough to hold the Xing header (at least 128 kbps for MPEG1, 64 kbps for MPEG2)
    const isMpeg1 = refHeader.isMpeg1;
    const bitrateIdx = isMpeg1 ? 9 : 8; // 128 kbps (MPEG1) or 64 kbps (MPEG2/2.5)
    const bitrateKbps = isMpeg1 ? BITRATES_V1_L3[bitrateIdx] : BITRATES_V2_L3[bitrateIdx];
    const frameSize = Math.floor(((isMpeg1 ? 144 : 72) * (bitrateKbps * 1000)) / refHeader.sampleRate);

    const frame = new Uint8Array(frameSize);
    frame[0] = 0xff;
    frame[1] = 0xe0 | (refHeader.versionBits << 3) | (1 << 1) | 1; // Layer III, no CRC
    frame[2] = (bitrateIdx << 4) | (refHeader.srIdx << 2);
    frame[3] = refHeader.channelMode << 6;

    const xingOff = 4 + refHeader.sideInfoSize;
    if (xingOff + 16 > frameSize) return null;

    frame[xingOff] = 0x58;     // 'X'
    frame[xingOff + 1] = 0x69; // 'i'
    frame[xingOff + 2] = 0x6e; // 'n'
    frame[xingOff + 3] = 0x67; // 'g'

    const dv = new DataView(frame.buffer);
    dv.setUint32(xingOff + 4, 0x00000003, false); // FRAMES_FLAG | BYTES_FLAG
    dv.setUint32(xingOff + 8, Math.min(0xffffffff, totalFrames >>> 0), false);
    dv.setUint32(xingOff + 12, Math.min(0xffffffff, (frameSize + totalAudioBytes) >>> 0), false);
    return frame;
  }

  async function findAudioBounds(blob) {
    let startOffset = 0;
    const head = await readSlice(blob, 0, Math.min(blob.size, 16));
    if (head.length >= 10 && head[0] === 0x49 && head[1] === 0x44 && head[2] === 0x33) {
      const id3Size =
        ((head[6] & 0x7f) << 21) |
        ((head[7] & 0x7f) << 14) |
        ((head[8] & 0x7f) << 7) |
        (head[9] & 0x7f);
      const hasFooter = (head[5] & 0x10) !== 0;
      startOffset = 10 + id3Size + (hasFooter ? 10 : 0);
    }

    let endOffset = blob.size;
    if (endOffset > 128) {
      const tailLen = Math.min(endOffset, 256);
      const tail = await readSlice(blob, endOffset - tailLen, endOffset);
      if (
        tail.length >= 128 &&
        tail[tail.length - 128] === 0x54 &&
        tail[tail.length - 127] === 0x41 &&
        tail[tail.length - 126] === 0x47
      ) {
        endOffset -= 128;
      }
      // Strip APEv2 footer if immediately before ID3v1 / EOF
      const apeEnd = endOffset;
      if (apeEnd >= 32) {
        const apeTail = await readSlice(blob, apeEnd - 32, apeEnd);
        const sig = String.fromCharCode(...apeTail.subarray(0, 8));
        if (sig === 'APETAGEX') {
          const dv = new DataView(apeTail.buffer, apeTail.byteOffset, apeTail.byteLength);
          const tagSize = dv.getUint32(12, true); // includes footer, excludes optional 32B header
          const flags = dv.getUint32(20, true);
          const hasApeHeader = (flags & 0x80000000) !== 0;
          const totalApe = tagSize + (hasApeHeader ? 32 : 0);
          if (totalApe > 0 && totalApe < apeEnd - startOffset) {
            endOffset -= totalApe;
          }
        }
      }
    }

    return { startOffset, endOffset };
  }

  async function findFirstSync(blob, startOffset, endOffset) {
    const probeLen = Math.min(endOffset - startOffset, 65536);
    if (probeLen < 48) return null;
    const buf = await readSlice(blob, startOffset, startOffset + probeLen);

    for (let i = 0; i + 8 < buf.length; i++) {
      if (buf[i] !== 0xff || (buf[i + 1] & 0xe0) !== 0xe0) continue;
      const h1 = parseFrameHeader(buf, i);
      if (!h1) continue;
      const nextPos = i + h1.frameSize;
      if (nextPos + 4 > buf.length) continue;
      const h2 = parseFrameHeader(buf, nextPos);
      if (!h2 || h2.versionBits !== h1.versionBits || h2.sampleRate !== h1.sampleRate) continue;

      // Confirm a 3rd frame if inside probe buffer
      const thirdPos = nextPos + h2.frameSize;
      if (thirdPos + 4 <= buf.length) {
        const h3 = parseFrameHeader(buf, thirdPos);
        if (!h3 || h3.versionBits !== h1.versionBits || h3.sampleRate !== h1.sampleRate) continue;
      }

      const absOffset = startOffset + i;
      if (isXingOrVbriFrame(buf, i, h1)) {
        return {
          audioStart: absOffset + h1.frameSize,
          firstHeader: h2,
          hadXing: true,
        };
      }
      return {
        audioStart: absOffset,
        firstHeader: h1,
        hadXing: false,
      };
    }

    return null;
  }

  async function canHandleMp3(blob) {
    if (!blob || blob.size < 128) return false;
    try {
      const { startOffset, endOffset } = await findAudioBounds(blob);
      if (endOffset <= startOffset) return false;
      const sync = await findFirstSync(blob, startOffset, endOffset);
      return Boolean(sync);
    } catch {
      return false;
    }
  }

  async function processMp3(blob, options = {}) {
    const {
      mode = 'full',
      startSec = 0,
      endSec = null,
      repeats = 1,
      onProgress = null,
    } = options;

    const { startOffset, endOffset } = await findAudioBounds(blob);
    const sync = await findFirstSync(blob, startOffset, endOffset);
    if (!sync) {
      throw new Error('MP3_UNSUPPORTED');
    }

    const isRange = mode === 'range' && Number.isFinite(endSec) && endSec > startSec;
    const SCAN_CHUNK = 4 * 1024 * 1024; // 4 MiB streaming scan window

    let filePos = sync.audioStart;
    let elapsed = 0;
    let clipStartByte = isRange ? null : sync.audioStart;
    let clipEndByte = sync.audioStart;
    let clipFrames = 0;
    let firstBitrate = null;
    let isVbr = false;
    let refHeader = sync.firstHeader;

    const totalScanBytes = Math.max(1, endOffset - sync.audioStart);
    let lastReportedPct = -1;

    while (filePos + 4 <= endOffset) {
      const readEnd = Math.min(endOffset, filePos + SCAN_CHUNK);
      const buf = await readSlice(blob, filePos, readEnd);
      let pos = 0;
      let reachedRangeEnd = false;

      while (pos + 4 <= buf.length) {
        const hdr = parseFrameHeader(buf, pos);
        if (!hdr) {
          // Resync forward within buffer
          pos += 1;
          continue;
        }

        if (pos + hdr.frameSize > buf.length) {
          // Frame straddles chunk boundary; advance filePos to start of this frame
          break;
        }

        const absFrameStart = filePos + pos;
        const absFrameEnd = absFrameStart + hdr.frameSize;
        const frameStartTime = elapsed;
        const frameEndTime = elapsed + hdr.duration;

        if (!isRange) {
          if (firstBitrate === null) {
            firstBitrate = hdr.bitrateKbps;
            refHeader = hdr;
          } else if (hdr.bitrateKbps !== firstBitrate) {
            isVbr = true;
          }
          clipEndByte = absFrameEnd;
          clipFrames += 1;
        } else {
          if (clipStartByte === null && frameEndTime > startSec) {
            clipStartByte = absFrameStart;
            firstBitrate = hdr.bitrateKbps;
            refHeader = hdr;
          }
          if (clipStartByte !== null) {
            if (frameStartTime >= endSec) {
              reachedRangeEnd = true;
              break;
            }
            if (hdr.bitrateKbps !== firstBitrate) {
              isVbr = true;
            }
            clipEndByte = absFrameEnd;
            clipFrames += 1;
          }
        }

        elapsed = frameEndTime;
        pos += hdr.frameSize;
      }

      if (reachedRangeEnd) break;

      if (pos === 0) {
        // Incomplete trailing frame at very end of file
        break;
      }

      filePos += pos;

      if (onProgress) {
        const pct = Math.min(99, Math.round(((filePos - sync.audioStart) / totalScanBytes) * 100));
        if (pct !== lastReportedPct) {
          lastReportedPct = pct;
          onProgress(pct);
        }
      }
    }

    if (clipStartByte === null || clipEndByte <= clipStartByte || clipFrames === 0) {
      throw new Error('Seçilen dakika aralığında ses bulunamadı.');
    }

    const clipBytes = clipEndByte - clipStartByte;
    const clipSlice = blob.slice(clipStartByte, clipEndByte);
    const parts = [];

    if (isVbr && refHeader) {
      const xingFrame = buildXingFrame(refHeader, clipFrames * repeats, clipBytes * repeats);
      if (xingFrame) parts.push(xingFrame);
    }

    for (let i = 0; i < repeats; i++) {
      parts.push(clipSlice);
    }

    if (onProgress) onProgress(100);
    return new Blob(parts, { type: 'audio/mpeg' });
  }

  const api = { canHandleMp3, processMp3 };
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  } else {
    window.MediaMp3 = api;
  }
})();
