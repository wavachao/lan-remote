import type { VideoCodec } from "../types/ipc";

export interface AnnexBNal {
  /** NAL unit bytes without the 3- or 4-byte start code. */
  payload: Uint8Array;
  /** H.264 NAL unit type (`payload[0] & 0x1f`) or H.265 (`(payload[0] >> 1) & 0x3f`). */
  nalType: number;
}

/**
 * Split an Annex-B byte stream (`00 00 01` or `00 00 00 01` start codes) into individual NAL units.
 */
export function splitAnnexBNals(data: Uint8Array, codec: VideoCodec): AnnexBNal[] {
  const nals: AnnexBNal[] = [];
  const len = data.length;
  let i = 0;

  const findNextStartCode = (from: number): { pos: number; scLen: number } | null => {
    let p = from;
    while (p + 2 < len) {
      if (data[p] === 0x00 && data[p + 1] === 0x00) {
        if (data[p + 2] === 0x01) {
          return { pos: p, scLen: 3 };
        }
        if (p + 3 < len && data[p + 2] === 0x00 && data[p + 3] === 0x01) {
          return { pos: p, scLen: 4 };
        }
      }
      p++;
    }
    return null;
  };

  let cur = findNextStartCode(i);
  while (cur !== null) {
    const nalStart = cur.pos + cur.scLen;
    const next = findNextStartCode(nalStart);
    const nalEnd = next !== null ? next.pos : len;
    if (nalEnd > nalStart) {
      const payload = data.subarray(nalStart, nalEnd);
      const firstByte = payload[0] ?? 0;
      const nalType = codec === "H264" ? firstByte & 0x1f : (firstByte >> 1) & 0x3f;
      nals.push({ payload, nalType });
    }
    cur = next;
  }

  return nals;
}

function toHex2(v: number): string {
  return v.toString(16).padStart(2, "0");
}

/**
 * Derive an RFC 6381 `avc1.PPCCLL` codec string from an H.264 SPS NAL unit.
 */
export function buildAvcCodecString(sps: Uint8Array): string {
  if (sps.length < 4) {
    return "avc1.42e01f";
  }
  const profileIdc = sps[1] ?? 0x42;
  const profileCompat = sps[2] ?? 0xe0;
  const levelIdc = sps[3] ?? 0x1f;
  return `avc1.${toHex2(profileIdc)}${toHex2(profileCompat)}${toHex2(levelIdc)}`;
}

/**
 * Build an ISO/IEC 14496-15 `AVCDecoderConfigurationRecord` (`avcC`) from SPS and PPS NAL units.
 */
export function buildAvcCDescription(sps: Uint8Array, pps: Uint8Array): Uint8Array {
  const totalLen = 7 + 2 + sps.length + 1 + 2 + pps.length;
  const out = new Uint8Array(totalLen);
  let off = 0;
  out[off++] = 1; // configurationVersion
  out[off++] = sps[1] ?? 0x42; // AVCProfileIndication
  out[off++] = sps[2] ?? 0xe0; // profile_compatibility
  out[off++] = sps[3] ?? 0x1f; // AVCLevelIndication
  out[off++] = 0xff; // 6 bits reserved (111111) + 2 bits lengthSizeMinusOne (3 => 4-byte NAL length)
  out[off++] = 0xe1; // 3 bits reserved (111) + 5 bits numOfSequenceParameterSets (1)
  out[off++] = (sps.length >> 8) & 0xff;
  out[off++] = sps.length & 0xff;
  out.set(sps, off);
  off += sps.length;
  out[off++] = 1; // numOfPictureParameterSets
  out[off++] = (pps.length >> 8) & 0xff;
  out[off++] = pps.length & 0xff;
  out.set(pps, off);
  return out;
}

/**
 * Pack H.264 NAL units into 4-byte big-endian length-prefixed AVCC format expected by WebCodecs
 * when configured with an `avcC` description.
 */
export function packNalsToAvcc(nals: AnnexBNal[]): Uint8Array {
  let total = 0;
  for (const n of nals) {
    total += 4 + n.payload.length;
  }
  const out = new Uint8Array(total);
  const view = new DataView(out.buffer);
  let off = 0;
  for (const n of nals) {
    view.setUint32(off, n.payload.length, false);
    off += 4;
    out.set(n.payload, off);
    off += n.payload.length;
  }
  return out;
}

function bytesEqual(a: Uint8Array | null, b: Uint8Array): boolean {
  if (a === null || a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

export interface WebCodecsSinkCallbacks {
  onFrame: (frame: VideoFrame) => void;
  onError: (message: string) => void;
  onStatusChange: (status: "waiting_keyframe" | "decoding" | "unsupported" | "error") => void;
}

/**
 * Stateful WebCodecs `VideoDecoder` pipeline handling Annex-B H.264 (via `avcC` + AVCC)
 * and H.265 streams with automatic SPS/PPS tracking and guaranteed `VideoFrame.close()`.
 */
export class WebCodecsVideoPipeline {
  private decoder: VideoDecoder | null = null;
  private configuredCodec: VideoCodec | null = null;
  private configuredWidth = 0;
  private configuredHeight = 0;
  private sps: Uint8Array | null = null;
  private pps: Uint8Array | null = null;
  private hevcConfigAnnexB: Uint8Array | null = null;
  private awaitingKeyframe = true;
  private closed = false;
  private readonly callbacks: WebCodecsSinkCallbacks;

  constructor(callbacks: WebCodecsSinkCallbacks) {
    this.callbacks = callbacks;
    if (typeof VideoDecoder === "undefined") {
      this.callbacks.onStatusChange("unsupported");
    } else {
      this.callbacks.onStatusChange("waiting_keyframe");
    }
  }

  public isSupported(): boolean {
    return typeof VideoDecoder !== "undefined";
  }

  public feedPacket(
    codec: VideoCodec,
    width: number,
    height: number,
    ptsUs: number,
    flags: number,
    annexB: Uint8Array,
  ): void {
    if (this.closed || typeof VideoDecoder === "undefined" || annexB.length === 0) {
      return;
    }

    if (codec === "H264") {
      this.feedH264(width, height, ptsUs, flags, annexB);
    } else {
      this.feedH265(width, height, ptsUs, flags, annexB);
    }
  }

  private feedH264(
    width: number,
    height: number,
    ptsUs: number,
    flags: number,
    annexB: Uint8Array,
  ): void {
    const nals = splitAnnexBNals(annexB, "H264");
    if (nals.length === 0) return;

    let configChanged = false;
    let hasIdr = (flags & 0x01) !== 0;
    const sliceNals: AnnexBNal[] = [];

    for (const nal of nals) {
      if (nal.nalType === 7) {
        if (!bytesEqual(this.sps, nal.payload)) {
          this.sps = new Uint8Array(nal.payload);
          configChanged = true;
        }
      } else if (nal.nalType === 8) {
        if (!bytesEqual(this.pps, nal.payload)) {
          this.pps = new Uint8Array(nal.payload);
          configChanged = true;
        }
      } else if (nal.nalType === 5) {
        hasIdr = true;
        sliceNals.push(nal);
      } else if (nal.nalType === 1 || nal.nalType === 2 || nal.nalType === 3 || nal.nalType === 4) {
        sliceNals.push(nal);
      }
    }

    const dimsChanged =
      this.configuredCodec !== "H264" ||
      (width > 0 && width !== this.configuredWidth) ||
      (height > 0 && height !== this.configuredHeight);

    if ((this.decoder === null || configChanged || dimsChanged) && this.sps && this.pps) {
      this.configureH264(width, height, this.sps, this.pps);
    }

    if (sliceNals.length === 0 || this.decoder === null || this.decoder.state !== "configured") {
      return;
    }

    if (this.awaitingKeyframe) {
      if (!hasIdr) return;
      this.awaitingKeyframe = false;
    }

    // Drop delta frames if decoder queue backs up to keep interactive latency ultra-low.
    if (!hasIdr && this.decoder.decodeQueueSize > 3) {
      return;
    }

    const avccPayload = packNalsToAvcc(sliceNals);
    try {
      const chunk = new EncodedVideoChunk({
        type: hasIdr ? "key" : "delta",
        timestamp: ptsUs,
        data: avccPayload,
      });
      this.decoder.decode(chunk);
    } catch (err) {
      this.awaitingKeyframe = true;
      this.callbacks.onError(`H.264 decode failed: ${String(err)}`);
    }
  }

  private configureH264(
    width: number,
    height: number,
    sps: Uint8Array,
    pps: Uint8Array,
  ): void {
    this.ensureDecoder();
    if (!this.decoder) return;

    const codecStr = buildAvcCodecString(sps);
    const description = buildAvcCDescription(sps, pps);

    try {
      this.decoder.configure({
        codec: codecStr,
        codedWidth: width > 0 ? width : undefined,
        codedHeight: height > 0 ? height : undefined,
        description,
        hardwareAcceleration: "prefer-hardware",
        optimizeForLatency: true,
      });
      this.configuredCodec = "H264";
      this.configuredWidth = width;
      this.configuredHeight = height;
      this.awaitingKeyframe = true;
    } catch (err) {
      this.callbacks.onStatusChange("error");
      this.callbacks.onError(`VideoDecoder.configure(${codecStr}) failed: ${String(err)}`);
    }
  }

  private feedH265(
    width: number,
    height: number,
    ptsUs: number,
    flags: number,
    annexB: Uint8Array,
  ): void {
    const nals = splitAnnexBNals(annexB, "H265");
    if (nals.length === 0) return;

    let hasConfig = (flags & 0x02) !== 0;
    let hasIdr = (flags & 0x01) !== 0;
    let hasSlice = false;

    for (const nal of nals) {
      if (nal.nalType === 32 || nal.nalType === 33 || nal.nalType === 34) {
        hasConfig = true;
      } else if (nal.nalType === 19 || nal.nalType === 20 || nal.nalType === 21) {
        hasIdr = true;
        hasSlice = true;
      } else if (nal.nalType <= 9) {
        hasSlice = true;
      }
    }

    if (hasConfig && !hasSlice) {
      this.hevcConfigAnnexB = new Uint8Array(annexB);
    }

    const dimsChanged =
      this.configuredCodec !== "H265" ||
      (width > 0 && width !== this.configuredWidth) ||
      (height > 0 && height !== this.configuredHeight);

    if (this.decoder === null || dimsChanged) {
      this.ensureDecoder();
      if (this.decoder) {
        try {
          this.decoder.configure({
            codec: "hev1.1.6.L93.B0",
            codedWidth: width > 0 ? width : undefined,
            codedHeight: height > 0 ? height : undefined,
            hardwareAcceleration: "prefer-hardware",
            optimizeForLatency: true,
          });
          this.configuredCodec = "H265";
          this.configuredWidth = width;
          this.configuredHeight = height;
          this.awaitingKeyframe = true;
        } catch (err) {
          this.callbacks.onStatusChange("error");
          this.callbacks.onError(`H.265 configure failed: ${String(err)}`);
          return;
        }
      }
    }

    if (!hasSlice || this.decoder === null || this.decoder.state !== "configured") {
      return;
    }

    if (this.awaitingKeyframe) {
      if (!hasIdr) return;
      this.awaitingKeyframe = false;
    }

    if (!hasIdr && this.decoder.decodeQueueSize > 3) {
      return;
    }

    let payload = annexB;
    if (hasIdr && !hasConfig && this.hevcConfigAnnexB !== null) {
      const merged = new Uint8Array(this.hevcConfigAnnexB.length + annexB.length);
      merged.set(this.hevcConfigAnnexB, 0);
      merged.set(annexB, this.hevcConfigAnnexB.length);
      payload = merged;
    }

    try {
      this.decoder.decode(
        new EncodedVideoChunk({
          type: hasIdr ? "key" : "delta",
          timestamp: ptsUs,
          data: payload,
        }),
      );
    } catch (err) {
      this.awaitingKeyframe = true;
      this.callbacks.onError(`H.265 decode failed: ${String(err)}`);
    }
  }

  private ensureDecoder(): void {
    if (this.decoder && this.decoder.state !== "closed") {
      return;
    }
    this.decoder = new VideoDecoder({
      output: (frame: VideoFrame) => {
        try {
          if (!this.closed) {
            this.callbacks.onStatusChange("decoding");
            this.callbacks.onFrame(frame);
          }
        } finally {
          frame.close();
        }
      },
      error: (err: DOMException) => {
        this.awaitingKeyframe = true;
        this.callbacks.onError(`WebCodecs decoder error: ${err.message}`);
      },
    });
  }

  public reset(): void {
    this.awaitingKeyframe = true;
    this.sps = null;
    this.pps = null;
    this.hevcConfigAnnexB = null;
    this.configuredCodec = null;
    if (this.decoder && this.decoder.state !== "closed") {
      try {
        this.decoder.reset();
      } catch {
        // Ignore reset error on closing decoder
      }
    }
    this.callbacks.onStatusChange("waiting_keyframe");
  }

  public close(): void {
    this.closed = true;
    if (this.decoder && this.decoder.state !== "closed") {
      try {
        this.decoder.close();
      } catch {
        // Ignore close error
      }
    }
    this.decoder = null;
  }
}
