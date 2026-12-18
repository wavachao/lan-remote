/**
 * Low-latency Web Audio API jitter-buffered player for interleaved `PCM_S16LE` frames.
 * Explicitly supports mute/unmute and browser user-gesture AudioContext resumption.
 */
export class PcmAudioPlayer {
  private ctx: AudioContext | null = null;
  private gainNode: GainNode | null = null;
  private nextPlayTime = 0;
  private muted = false;
  private currentSampleRate = 48000;
  private readonly targetJitterSec = 0.04;
  private readonly maxDriftSec = 0.16;

  public isMuted(): boolean {
    return this.muted;
  }

  public setMuted(muted: boolean): void {
    this.muted = muted;
    if (this.gainNode && this.ctx) {
      this.gainNode.gain.setTargetAtTime(muted ? 0 : 1, this.ctx.currentTime, 0.01);
    }
  }

  /** Must be called from a user interaction (click/keydown) to satisfy WebView autoplay rules. */
  public async resume(): Promise<void> {
    this.ensureContext(this.currentSampleRate);
    if (this.ctx && this.ctx.state === "suspended") {
      try {
        await this.ctx.resume();
      } catch {
        // Autoplay may still be blocked until next gesture
      }
    }
  }

  public enqueuePcm16(pcmBytes: Uint8Array, sampleRate: number, channels: number): void {
    if (this.muted || channels < 1 || channels > 8 || sampleRate < 8000 || pcmBytes.byteLength < 2) {
      return;
    }

    const bytesPerFrame = channels * 2;
    const frameCount = Math.floor(pcmBytes.byteLength / bytesPerFrame);
    if (frameCount <= 0) return;

    this.ensureContext(sampleRate);
    if (!this.ctx || !this.gainNode || this.ctx.state !== "running") {
      return;
    }

    const buffer = this.ctx.createBuffer(channels, frameCount, sampleRate);
    const view = new DataView(pcmBytes.buffer, pcmBytes.byteOffset, frameCount * bytesPerFrame);

    for (let ch = 0; ch < channels; ch++) {
      const channelData = buffer.getChannelData(ch);
      for (let i = 0; i < frameCount; i++) {
        const sampleInt16 = view.getInt16((i * channels + ch) * 2, true);
        channelData[i] = sampleInt16 / 32768.0;
      }
    }

    const now = this.ctx.currentTime;
    if (this.nextPlayTime < now || this.nextPlayTime - now > this.maxDriftSec) {
      this.nextPlayTime = now + this.targetJitterSec;
    }

    const source = this.ctx.createBufferSource();
    source.buffer = buffer;
    source.connect(this.gainNode);
    source.start(this.nextPlayTime);
    this.nextPlayTime += buffer.duration;
  }

  private ensureContext(sampleRate: number): void {
    if (this.ctx && this.currentSampleRate === sampleRate && this.ctx.state !== "closed") {
      return;
    }
    if (this.ctx && this.ctx.state !== "closed") {
      void this.ctx.close();
    }
    this.currentSampleRate = sampleRate;
    const AudioCtx = window.AudioContext;
    if (!AudioCtx) return;

    try {
      this.ctx = new AudioCtx({ sampleRate, latencyHint: "interactive" });
    } catch {
      this.ctx = new AudioCtx({ latencyHint: "interactive" });
    }
    this.gainNode = this.ctx.createGain();
    this.gainNode.gain.value = this.muted ? 0 : 1;
    this.gainNode.connect(this.ctx.destination);
    this.nextPlayTime = 0;
  }

  public close(): void {
    if (this.ctx && this.ctx.state !== "closed") {
      void this.ctx.close();
    }
    this.ctx = null;
    this.gainNode = null;
    this.nextPlayTime = 0;
  }
}
