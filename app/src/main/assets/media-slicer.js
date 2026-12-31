(() => {
  'use strict';

  function sniffCodecFromBytes(u8) {
    const ascii = new TextDecoder('latin1').decode(u8);
    if (ascii.includes('hvc1') || ascii.includes('hev1')) return 'hevc';
    if (ascii.includes('avc1') || ascii.includes('avc3')) return 'h264';
    if (ascii.includes('av01')) return 'av1';
    if (ascii.includes('vp09')) return 'vp9';
    return 'unknown';
  }

  async function probeVideo(file) {
    const headBuf = await file.slice(0, Math.min(file.size, 131072)).arrayBuffer();
    const codec = sniffCodecFromBytes(new Uint8Array(headBuf));
    const url = URL.createObjectURL(file);
    try {
      const meta = await new Promise((resolve, reject) => {
        const v = document.createElement('video');
        v.preload = 'metadata';
        v.muted = true;
        v.playsInline = true;
        const timer = setTimeout(() => reject(new Error('视频探测超时')), 8000);
        v.onloadedmetadata = () => {
          clearTimeout(timer);
          resolve({
            width: v.videoWidth || 0,
            height: v.videoHeight || 0,
            duration: Number.isFinite(v.duration) ? v.duration : 0
          });
        };
        v.onerror = () => {
          clearTimeout(timer);
          reject(new Error('浏览器无法解析该视频封装'));
        };
        v.src = url;
      });
      const over4k = meta.width > 3840 || meta.height > 2160;
      const unsupportedHw = codec === 'av1';
      const needsSlice = over4k || unsupportedHw;
      const reason = over4k
        ? `分辨率 ${meta.width}×${meta.height} 超出单盒 4K 硬解上限，建议按屏切片转码`
        : unsupportedHw
          ? `编码格式 (${codec}) 建议在 PC 端硬件转码为 H.264`
          : `单盒可硬解直播 (${meta.width}×${meta.height}, ${codec.toUpperCase()})，无需转码分割，直接原片下发 + GPU 裁切`;
      return { ...meta, codec, needsSlice, reason };
    } finally {
      URL.revokeObjectURL(url);
    }
  }

  // ---- Zero-dependency ISO-BMFF (MP4) Muxer for H.264 (avc1) ----
  function u32be(v) { return [(v >>> 24) & 255, (v >>> 16) & 255, (v >>> 8) & 255, v & 255]; }
  function u16be(v) { return [(v >>> 8) & 255, v & 255]; }
  function strBytes(s) { return Array.from(s, c => c.charCodeAt(0) & 255); }
  function concatU8(parts) {
    let total = 0;
    for (const p of parts) total += p.length;
    const out = new Uint8Array(total);
    let off = 0;
    for (const p of parts) { out.set(p, off); off += p.length; }
    return out;
  }
  function box(type, ...children) {
    const body = concatU8(children.map(c => (c instanceof Uint8Array ? c : new Uint8Array(c))));
    const head = new Uint8Array(8);
    head.set(u32be(8 + body.length), 0);
    head.set(strBytes(type), 4);
    return concatU8([head, body]);
  }
  function fullBox(type, version, flags, ...children) {
    const vf = new Uint8Array([version & 255, (flags >>> 16) & 255, (flags >>> 8) & 255, flags & 255]);
    return box(type, vf, ...children);
  }

  function muxAvcToMp4(samples, avcC, width, height, timescale = 90000) {
    const sampleCount = samples.length;
    if (sampleCount === 0) throw new Error('无有效视频帧可封装');

    const deltas = [];
    let totalDuration = 0;
    for (let i = 0; i < sampleCount; i++) {
      const nextTs = i + 1 < sampleCount ? samples[i + 1].tsUs : (samples[i].tsUs + Math.max(16667, samples[i].durUs || 33333));
      const dt = Math.max(1, Math.round((nextTs - samples[i].tsUs) * timescale / 1e6));
      deltas.push(dt);
      totalDuration += dt;
    }

    const ftyp = box('ftyp', strBytes('isom'), u32be(0x200), strBytes('isomiso2avc1mp41'));
    let mdatSize = 8;
    for (const s of samples) mdatSize += s.data.length;
    const mdatHead = new Uint8Array(8);
    mdatHead.set(u32be(mdatSize), 0);
    mdatHead.set(strBytes('mdat'), 4);
    const mdatPayload = concatU8(samples.map(s => s.data));
    const mdat = concatU8([mdatHead, mdatPayload]);
    const firstChunkOffset = ftyp.length + 8;

    const matrix = [
      ...u32be(0x00010000), ...u32be(0), ...u32be(0),
      ...u32be(0), ...u32be(0x00010000), ...u32be(0),
      ...u32be(0), ...u32be(0), ...u32be(0x40000000)
    ];

    const mvhd = fullBox('mvhd', 0, 0,
      u32be(0), u32be(0), u32be(timescale), u32be(totalDuration),
      u32be(0x00010000), u16be(0x0100), new Uint8Array(10),
      matrix, new Uint8Array(24), u32be(2)
    );

    const tkhd = fullBox('tkhd', 0, 3,
      u32be(0), u32be(0), u32be(1), u32be(0), u32be(totalDuration),
      new Uint8Array(8), u16be(0), u16be(0), u16be(0), u16be(0),
      matrix, u32be(width << 16), u32be(height << 16)
    );

    const mdhd = fullBox('mdhd', 0, 0,
      u32be(0), u32be(0), u32be(timescale), u32be(totalDuration),
      u16be(0x55c4), u16be(0)
    );

    const hdlr = fullBox('hdlr', 0, 0,
      u32be(0), strBytes('vide'), new Uint8Array(12), strBytes('VideoHandler\0')
    );

    const vmhd = fullBox('vmhd', 0, 1, new Uint8Array(8));
    const urlBox = fullBox('url ', 0, 1);
    const dref = fullBox('dref', 0, 0, u32be(1), urlBox);
    const dinf = box('dinf', dref);

    const avcCBox = box('avcC', avcC);
    const avc1 = box('avc1',
      new Uint8Array(6), u16be(1), new Uint8Array(16),
      u16be(width), u16be(height),
      u32be(0x00480000), u32be(0x00480000), u32be(0), u16be(1),
      new Uint8Array(32), u16be(0x0018), u16be(0xffff),
      avcCBox
    );
    const stsd = fullBox('stsd', 0, 0, u32be(1), avc1);

    // Run-length encode stts
    const sttsRuns = [];
    for (const dt of deltas) {
      if (sttsRuns.length && sttsRuns[sttsRuns.length - 1][1] === dt) {
        sttsRuns[sttsRuns.length - 1][0]++;
      } else {
        sttsRuns.push([1, dt]);
      }
    }
    const sttsData = new Uint8Array(4 + sttsRuns.length * 8);
    sttsData.set(u32be(sttsRuns.length), 0);
    sttsRuns.forEach(([cnt, dt], i) => {
      sttsData.set(u32be(cnt), 4 + i * 8);
      sttsData.set(u32be(dt), 8 + i * 8);
    });
    const stts = fullBox('stts', 0, 0, sttsData);

    const keyframes = [];
    samples.forEach((s, i) => { if (s.key) keyframes.push(i + 1); });
    const stssData = new Uint8Array(4 + keyframes.length * 4);
    stssData.set(u32be(keyframes.length), 0);
    keyframes.forEach((k, i) => stssData.set(u32be(k), 4 + i * 4));
    const stss = fullBox('stss', 0, 0, stssData);

    const stsc = fullBox('stsc', 0, 0, u32be(1), u32be(1), u32be(sampleCount), u32be(1));
    const stszData = new Uint8Array(8 + sampleCount * 4);
    stszData.set(u32be(0), 0);
    stszData.set(u32be(sampleCount), 4);
    samples.forEach((s, i) => stszData.set(u32be(s.data.length), 8 + i * 4));
    const stsz = fullBox('stsz', 0, 0, stszData);
    const stco = fullBox('stco', 0, 0, u32be(1), u32be(firstChunkOffset));

    const stbl = box('stbl', stsd, stts, stss, stsc, stsz, stco);
    const minf = box('minf', vmhd, dinf, stbl);
    const mdia = box('mdia', mdhd, hdlr, minf);
    const trak = box('trak', tkhd, mdia);
    const moov = box('moov', mvhd, trak);

    return new Blob([ftyp, mdat, moov], { type: 'video/mp4' });
  }

  async function encodeSingleSlice(videoEl, slice, fps, onProgress) {
    if (typeof VideoEncoder === 'undefined' || typeof VideoFrame === 'undefined') {
      throw new Error('当前浏览器不支持 WebCodecs 硬件编码（请使用 Chrome/Edge 94+）');
    }
    const outW = Math.max(64, (slice.outW || 1920) & ~1);
    const outH = Math.max(64, (slice.outH || 1080) & ~1);
    const srcW = videoEl.videoWidth;
    const srcH = videoEl.videoHeight;
    const sx = Math.round((slice.cropLeft || 0) * srcW);
    const sy = Math.round((slice.cropTop || 0) * srcH);
    const sw = Math.max(2, Math.round(((slice.cropRight ?? 1) - (slice.cropLeft || 0)) * srcW));
    const sh = Math.max(2, Math.round(((slice.cropBottom ?? 1) - (slice.cropTop || 0)) * srcH));

    const canvas = typeof OffscreenCanvas !== 'undefined'
      ? new OffscreenCanvas(outW, outH)
      : Object.assign(document.createElement('canvas'), { width: outW, height: outH });
    const ctx = canvas.getContext('2d', { alpha: false });

    const samples = [];
    let avcC = null;
    let encError = null;
    const encoder = new VideoEncoder({
      output(chunk, meta) {
        if (!avcC && meta && meta.decoderConfig && meta.decoderConfig.description) {
          avcC = new Uint8Array(meta.decoderConfig.description);
        }
        const data = new Uint8Array(chunk.byteLength);
        chunk.copyTo(data);
        samples.push({
          data,
          tsUs: chunk.timestamp,
          durUs: chunk.duration || Math.round(1e6 / fps),
          key: chunk.type === 'key'
        });
      },
      error(err) { encError = err; }
    });

    const codecStr = (outW * outH > 1920 * 1080) ? 'avc1.640033' : 'avc1.640028';
    encoder.configure({
      codec: codecStr,
      width: outW,
      height: outH,
      bitrate: outW * outH > 1920 * 1080 ? 18_000_000 : 10_000_000,
      framerate: fps,
      hardwareAcceleration: 'prefer-hardware',
      avc: { format: 'avc' }
    });

    const duration = videoEl.duration || 0;
    const totalFrames = Math.max(1, Math.floor(duration * fps));
    const stepSec = 1 / fps;

    for (let f = 0; f < totalFrames; f++) {
      if (encError) throw encError;
      const tSec = Math.min(duration - 0.001, f * stepSec);
      await new Promise((resolve) => {
        const onSeeked = () => { videoEl.removeEventListener('seeked', onSeeked); resolve(); };
        videoEl.addEventListener('seeked', onSeeked, { once: true });
        videoEl.currentTime = tSec;
      });
      ctx.fillStyle = '#000';
      ctx.fillRect(0, 0, outW, outH);
      ctx.drawImage(videoEl, sx, sy, sw, sh, 0, 0, outW, outH);

      const frame = new VideoFrame(canvas, {
        timestamp: Math.round(f * 1e6 / fps),
        duration: Math.round(1e6 / fps)
      });
      encoder.encode(frame, { keyFrame: f % Math.round(fps) === 0 });
      frame.close();

      while (encoder.encodeQueueSize > 8) {
        await new Promise(r => setTimeout(r, 8));
      }
      if (onProgress && (f % 5 === 0 || f === totalFrames - 1)) {
        onProgress((f + 1) / totalFrames);
      }
    }

    await encoder.flush();
    encoder.close();
    if (encError) throw encError;
    if (!avcC) throw new Error('编码器未返回 avcC 配置头');
    return muxAvcToMp4(samples, avcC, outW, outH);
  }

  async function sliceVideoForWall(file, slices, onProgress) {
    const fps = 30;
    const url = URL.createObjectURL(file);
    const v = document.createElement('video');
    v.muted = true;
    v.playsInline = true;
    v.preload = 'auto';
    v.src = url;
    await new Promise((resolve, reject) => {
      v.onloadeddata = resolve;
      v.onerror = () => reject(new Error('无法解码源视频'));
    });

    const baseName = file.name.replace(/\.[^.]+$/, '');
    const results = [];
    try {
      for (let i = 0; i < slices.length; i++) {
        const s = slices[i];
        const blob = await encodeSingleSlice(v, s, fps, (frac) => {
          if (onProgress) onProgress(i, slices.length, frac, s);
        });
        const tag = s.label || `r${(s.row || 0) + 1}c${(s.col || 0) + 1}`;
        results.push({
          host: s.host,
          filename: `${baseName}_${tag}.mp4`,
          blob
        });
      }
      return results;
    } finally {
      URL.revokeObjectURL(url);
    }
  }

  window.AmpMediaSlicer = {
    supported: () => typeof VideoEncoder !== 'undefined' && typeof VideoFrame !== 'undefined',
    probeVideo,
    sliceVideoForWall
  };
})();
