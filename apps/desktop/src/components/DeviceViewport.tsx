import React, { useCallback, useEffect, useRef, useState } from "react";
import {
  ArrowLeft,
  Bell,
  Camera,
  ClipboardCopy,
  Disc,
  FolderOpen,
  Home,
  LayoutGrid,
  Maximize2,
  Minimize2,
  MonitorOff,
  MousePointer2,
  Power,
  RefreshCw,
  RotateCw,
  Send,
  SlidersHorizontal,
  Smartphone,
  Volume1,
  Volume2,
  VolumeX,
  X,
} from "lucide-react";
import {
  broadcastGroupKey,
  broadcastGroupSystemAction,
  broadcastGroupText,
  broadcastGroupTouch,
  openInFileManager,
  requestKeyframe,
  sendClipboard,
  sendKey,
  sendMouse,
  sendSystemAction,
  sendText,
  sendTouch,
  startRecording,
  stopRecording,
  takeSnapshot,
  updateStreamConfig,
} from "../api/tauri";
import { useI18n } from "../i18n/I18nContext";
import { PcmAudioPlayer } from "../media/audioPlayer";
import { WebCodecsVideoPipeline } from "../media/h264";
import type {
  DeviceStateEvent,
  LocalPathPrefs,
  MediaWsEvent,
  MouseButton,
  NotifyFn,
  SessionMetrics,
  SessionSummary,
  StreamConfigMsg,
  SystemActionType,
  TouchAction,
  VideoCodec,
} from "../types/ipc";
import {
  CAPABILITIES,
  WS_PACKET_TYPE,
  defaultStreamConfig,
  extractKeyModifiers,
  parseAudioPacket,
  parseVideoPacket,
  webCodeToHid,
} from "../types/ipc";
import { FileManagerDrawer } from "./FileManagerDrawer";

interface DeviceViewportProps {
  session: SessionSummary;
  wsPort: number | null;
  groupSessionIds: string[];
  localPaths: LocalPathPrefs;
  fileRefreshToken?: number;
  compact?: boolean;
  onChangeDownloadDir: (dir: string) => void;
  onActiveRemotePathChange?: (sessionId: string, path: string | null) => void;
  onDisconnect: (sessionId: string) => void;
  onNotify: NotifyFn;
}

type DecoderStatus =
  | "connecting"
  | "waiting_keyframe"
  | "decoding"
  | "unsupported"
  | "error"
  | "disconnected";

interface WheelSwipeState {
  active: boolean;
  curX: number;
  curY: number;
  targetX: number;
  targetY: number;
  dirX: number;
  dirY: number;
  lastWheelAt: number;
  tickTimer: number | null;
}

function clamp(v: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, v));
}

function mapBrowserButton(btn: number): MouseButton {
  switch (btn) {
    case 0:
      return "Left";
    case 1:
      return "Middle";
    case 2:
      return "Right";
    case 3:
      return "Back";
    case 4:
      return "Forward";
    default:
      return "Left";
  }
}

export const DeviceViewport: React.FC<DeviceViewportProps> = ({
  session,
  wsPort,
  groupSessionIds,
  localPaths,
  fileRefreshToken = 0,
  compact = false,
  onChangeDownloadDir,
  onActiveRemotePathChange,
  onDisconnect,
  onNotify,
}) => {
  const { t } = useI18n();

  const canvasRef = useRef<HTMLCanvasElement | null>(null);
  const stageRef = useRef<HTMLDivElement | null>(null);
  const viewportStageRef = useRef<HTMLDivElement | null>(null);
  const imeInputRef = useRef<HTMLTextAreaElement | null>(null);
  const imeComposingRef = useRef<boolean>(false);
  const lastImeCommitRef = useRef<{ text: string; at: number }>({ text: "", at: 0 });
  const pipelineRef = useRef<WebCodecsVideoPipeline | null>(null);
  const audioRef = useRef<PcmAudioPlayer | null>(null);
  const wsRef = useRef<WebSocket | null>(null);
  const draggingRef = useRef<boolean>(false);
  const lastMoveSentRef = useRef<number>(0);

  const wheelSwipeRef = useRef<WheelSwipeState>({
    active: false,
    curX: 0.5,
    curY: 0.5,
    targetX: 0.5,
    targetY: 0.5,
    dirX: 0,
    dirY: 0,
    lastWheelAt: 0,
    tickTimer: null,
  });

  const isGroupBroadcastActive =
    groupSessionIds.length >= 2 && groupSessionIds.includes(session.session_id);

  const [decoderStatus, setDecoderStatus] = useState<DecoderStatus>("connecting");
  const [statusError, setStatusError] = useState<string | null>(null);
  const [activeCodec, setActiveCodec] = useState<VideoCodec>("H264");
  const [metrics, setMetrics] = useState<SessionMetrics | null>(null);
  const [deviceState, setDeviceState] = useState<DeviceStateEvent>({
    type: "device_state",
    width: session.screen_width || 1920,
    height: session.screen_height || 1080,
    rotation: session.rotation || 0,
    screen_on: true,
    battery_pct: 100,
  });

  const [inputMode, setInputMode] = useState<"touch" | "mouse">(
    session.platform === "Windows" ? "mouse" : "touch",
  );
  const [muted, setMuted] = useState<boolean>(false);
  const [recording, setRecording] = useState<boolean>(false);
  const [recordingSec, setRecordingSec] = useState<number>(0);
  const [isFullscreen, setIsFullscreen] = useState<boolean>(false);
  const [screenOff, setScreenOff] = useState<boolean>(false);
  const [showHud, setShowHud] = useState<boolean>(true);
  const [showFiles, setShowFiles] = useState<boolean>(false);
  const [showQuality, setShowQuality] = useState<boolean>(false);
  const [textInput, setTextInput] = useState<string>("");
  const [streamCfg, setStreamCfg] = useState<StreamConfigMsg>(defaultStreamConfig());
  const [lastRemoteClipboard, setLastRemoteClipboard] = useState<string | null>(null);

  const supportsScreenOff = (session.capabilities & CAPABILITIES.SCREEN_OFF) !== 0;

  useEffect(() => {
    if (!recording) {
      setRecordingSec(0);
      return;
    }
    const timer = window.setInterval(() => {
      setRecordingSec((s) => s + 1);
    }, 1000);
    return () => window.clearInterval(timer);
  }, [recording]);

  useEffect(() => {
    const onFsChange = () => {
      setIsFullscreen(document.fullscreenElement === stageRef.current);
    };
    document.addEventListener("fullscreenchange", onFsChange);
    return () => document.removeEventListener("fullscreenchange", onFsChange);
  }, []);

  useEffect(() => {
    if (!showFiles) {
      onActiveRemotePathChange?.(session.session_id, null);
    }
  }, [onActiveRemotePathChange, session.session_id, showFiles]);

  const handleFileManagerPathChange = useCallback(
    (path: string) => {
      onActiveRemotePathChange?.(session.session_id, path);
    },
    [onActiveRemotePathChange, session.session_id],
  );

  const handleToggleFullscreen = useCallback(async () => {
    const el = stageRef.current;
    if (!el) return;
    try {
      if (document.fullscreenElement === el) {
        await document.exitFullscreen();
      } else {
        await el.requestFullscreen();
      }
    } catch {
      // Ignore fullscreen denial
    }
  }, []);

  // Initialize WebCodecs video pipeline + Web Audio player + binary WS bridge
  useEffect(() => {
    const audio = new PcmAudioPlayer();
    audio.setMuted(muted);
    audioRef.current = audio;

    const pipeline = new WebCodecsVideoPipeline({
      onFrame: (frame) => {
        const canvas = canvasRef.current;
        if (!canvas) return;
        if (canvas.width !== frame.displayWidth || canvas.height !== frame.displayHeight) {
          canvas.width = frame.displayWidth;
          canvas.height = frame.displayHeight;
        }
        const ctx = canvas.getContext("2d", { alpha: false });
        if (ctx) {
          ctx.drawImage(frame, 0, 0, canvas.width, canvas.height);
        }
      },
      onError: (msg) => {
        setStatusError(msg);
      },
      onStatusChange: (st) => {
        setDecoderStatus(st);
        if (st === "decoding") {
          setStatusError(null);
        }
      },
    });
    pipelineRef.current = pipeline;

    if (wsPort === null) {
      return () => {
        pipeline.close();
        audio.close();
      };
    }

    let disposed = false;
    let reconnectTimer: number | null = null;

    const connectWs = () => {
      if (disposed) return;
      setDecoderStatus(pipeline.isSupported() ? "waiting_keyframe" : "unsupported");
      const url = `ws://127.0.0.1:${wsPort}/stream/${encodeURIComponent(session.session_id)}`;
      const ws = new WebSocket(url);
      ws.binaryType = "arraybuffer";
      wsRef.current = ws;

      ws.onmessage = (ev: MessageEvent) => {
        if (!(ev.data instanceof ArrayBuffer) || ev.data.byteLength === 0) return;
        const firstByte = new Uint8Array(ev.data, 0, 1)[0];
        if (firstByte === WS_PACKET_TYPE.VIDEO) {
          const pkt = parseVideoPacket(ev.data);
          if (pkt) {
            setActiveCodec(pkt.codec);
            pipeline.feedPacket(
              pkt.codec,
              pkt.width,
              pkt.height,
              pkt.ptsUs,
              pkt.flags,
              pkt.data,
            );
          }
        } else if (firstByte === WS_PACKET_TYPE.AUDIO) {
          const pkt = parseAudioPacket(ev.data);
          if (pkt) {
            audio.enqueuePcm16(pkt.data, pkt.sampleRate, pkt.channels);
          }
        } else if (firstByte === WS_PACKET_TYPE.EVENT) {
          try {
            const jsonStr = new TextDecoder().decode(new Uint8Array(ev.data, 1));
            const parsed = JSON.parse(jsonStr) as MediaWsEvent;
            if (parsed.type === "telemetry") {
              setMetrics(parsed.metrics);
              setRecording(parsed.metrics.recording);
            } else if (parsed.type === "device_state") {
              setDeviceState(parsed);
              setScreenOff(!parsed.screen_on);
            } else if (parsed.type === "clipboard") {
              setLastRemoteClipboard(parsed.text);
              onNotify(
                "info",
                t("toast.remoteClipboard", {
                  name: session.peer_name,
                  text: parsed.text.slice(0, 48),
                }),
              );
              if (navigator.clipboard && typeof navigator.clipboard.writeText === "function") {
                void navigator.clipboard.writeText(parsed.text).catch(() => undefined);
              }
            } else if (parsed.type === "disconnected") {
              setDecoderStatus("disconnected");
              setStatusError(parsed.reason);
            }
          } catch {
            // Ignore malformed event JSON
          }
        }
      };

      ws.onerror = () => {
        setStatusError(t("viewport.wsError"));
      };

      ws.onclose = () => {
        if (!disposed) {
          setDecoderStatus("disconnected");
          reconnectTimer = window.setTimeout(connectWs, 1500);
        }
      };
    };

    connectWs();

    return () => {
      disposed = true;
      if (reconnectTimer !== null) {
        window.clearTimeout(reconnectTimer);
      }
      if (wsRef.current) {
        wsRef.current.close();
        wsRef.current = null;
      }
      pipeline.close();
      pipelineRef.current = null;
      audio.close();
      audioRef.current = null;
    };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [session.session_id, wsPort]);

  useEffect(() => {
    audioRef.current?.setMuted(muted);
  }, [muted]);

  const unlockAudio = useCallback(() => {
    void audioRef.current?.resume();
  }, []);

  const focusImeProxy = useCallback((clientX?: number, clientY?: number) => {
    const ime = imeInputRef.current;
    if (!ime) return;
    if (clientX !== undefined && clientY !== undefined) {
      const box = viewportStageRef.current?.getBoundingClientRect();
      if (box && box.width > 0 && box.height > 0) {
        const relX = clamp(clientX - box.left, 8, Math.max(8, box.width - 24));
        const relY = clamp(clientY - box.top, 8, Math.max(8, box.height - 24));
        ime.style.left = `${Math.round(relX)}px`;
        ime.style.top = `${Math.round(relY)}px`;
      }
    }
    if (document.activeElement !== ime) {
      ime.focus({ preventScroll: true });
    }
  }, []);

  useEffect(() => {
    if (!compact) {
      focusImeProxy();
    }
  }, [compact, focusImeProxy, session.session_id]);

  const getNormalizedCoords = useCallback(
    (clientX: number, clientY: number): { x: number; y: number } | null => {
      const canvas = canvasRef.current;
      if (!canvas) return null;
      const rect = canvas.getBoundingClientRect();
      if (rect.width <= 0 || rect.height <= 0) return null;
      const x = clamp((clientX - rect.left) / rect.width, 0, 1);
      const y = clamp((clientY - rect.top) / rect.height, 0, 1);
      return { x, y };
    },
    [],
  );

  const dispatchTouch = useCallback(
    (action: TouchAction, xNorm: number, yNorm: number, pointerId = 0) => {
      const ev = {
        action,
        pointer_id: pointerId,
        x_norm: xNorm,
        y_norm: yNorm,
        pressure: action === "Up" || action === "Cancel" ? 0 : 1,
        screen_w: deviceState.width || 1920,
        screen_h: deviceState.height || 1080,
      };
      if (isGroupBroadcastActive) {
        void broadcastGroupTouch(groupSessionIds, ev);
      } else {
        void sendTouch(session.session_id, ev);
      }
    },
    [deviceState.height, deviceState.width, groupSessionIds, isGroupBroadcastActive, session.session_id],
  );

  const finishWheelSwipe = useCallback(() => {
    const st = wheelSwipeRef.current;
    if (st.tickTimer !== null) {
      window.clearInterval(st.tickTimer);
      st.tickTimer = null;
    }
    if (st.active) {
      st.active = false;
      dispatchTouch("Up", st.curX, st.curY, 0);
    }
  }, [dispatchTouch]);

  // Clean up any active simulated wheel swipe on unmount or mode change
  useEffect(() => {
    return () => {
      finishWheelSwipe();
    };
  }, [finishWheelSwipe, inputMode]);

  // Attach non-passive native wheel listener so preventDefault works cleanly without console warnings
  useEffect(() => {
    const canvas = canvasRef.current;
    if (!canvas) return;

    const onWheel = (e: WheelEvent) => {
      const coords = getNormalizedCoords(e.clientX, e.clientY);
      if (!coords) return;
      e.preventDefault();

      if (inputMode === "mouse") {
        const deltaY = Math.round(-e.deltaY);
        const deltaX = Math.round(e.deltaX);
        void sendMouse(session.session_id, {
          action: "Wheel",
          button: "None",
          x: coords.x,
          y: coords.y,
          delta_x: deltaX,
          delta_y: deltaY,
        });
        return;
      }

      // Touch mode: Ctrl + Wheel -> synthetic 2-finger pinch zoom
      if (e.ctrlKey) {
        finishWheelSwipe();
        const zoomOut = e.deltaY > 0;
        const startSpan = zoomOut ? 0.18 : 0.06;
        const endSpan = zoomOut ? 0.06 : 0.18;
        dispatchTouch("Down", clamp(coords.x - startSpan, 0.02, 0.98), coords.y, 0);
        dispatchTouch("Down", clamp(coords.x + startSpan, 0.02, 0.98), coords.y, 1);
        window.setTimeout(() => {
          dispatchTouch("Move", clamp(coords.x - endSpan, 0.02, 0.98), coords.y, 0);
          dispatchTouch("Move", clamp(coords.x + endSpan, 0.02, 0.98), coords.y, 1);
        }, 35);
        window.setTimeout(() => {
          dispatchTouch("Up", clamp(coords.x - endSpan, 0.02, 0.98), coords.y, 0);
          dispatchTouch("Up", clamp(coords.x + endSpan, 0.02, 0.98), coords.y, 1);
        }, 80);
        return;
      }

      // Do not clash with an active manual touch drag
      if (draggingRef.current) return;

      // Normalize wheel delta across pixel (0), line (1), and page (2) deltaModes
      const modeMultiplier = e.deltaMode === 1 ? 32 : e.deltaMode === 2 ? 320 : 1;
      const rawX = e.deltaX !== 0 ? e.deltaX : e.shiftKey ? e.deltaY : 0;
      const rawY = e.deltaX === 0 && e.shiftKey ? 0 : e.deltaY;
      const normX = rawX * modeMultiplier;
      const normY = rawY * modeMultiplier;

      if (Math.abs(normX) < 0.5 && Math.abs(normY) < 0.5) return;

      // Natural mobile swipe direction:
      // Wheel down (deltaY > 0) -> swipe finger UP (dy < 0) to scroll content down
      // Wheel right (deltaX > 0) -> swipe finger LEFT (dx < 0) to scroll content right
      const travelScale = 0.0019;
      const stepDx = clamp(-normX * travelScale, -0.34, 0.34);
      const stepDy = clamp(-normY * travelScale, -0.34, 0.34);

      const newDirX = Math.sign(stepDx);
      const newDirY = Math.sign(stepDy);

      // Keep anchor inside safe zone so scrolling never triggers edge-back, status bar, or home pill
      const anchorX = clamp(coords.x, 0.14, 0.86);
      const anchorY = clamp(coords.y, 0.18, 0.82);

      const st = wheelSwipeRef.current;
      const now = performance.now();

      const directionChanged =
        st.active &&
        ((newDirY !== 0 && st.dirY !== 0 && newDirY !== st.dirY) ||
          (newDirX !== 0 && st.dirX !== 0 && newDirX !== st.dirX));

      const hitsSafeBound =
        st.active &&
        ((stepDy < 0 && st.targetY <= 0.08) ||
          (stepDy > 0 && st.targetY >= 0.92) ||
          (stepDx < 0 && st.targetX <= 0.08) ||
          (stepDx > 0 && st.targetX >= 0.92));

      if (directionChanged || hitsSafeBound) {
        finishWheelSwipe();
      }

      if (!st.active) {
        st.active = true;
        st.curX = anchorX;
        st.curY = anchorY;
        st.targetX = clamp(anchorX + stepDx, 0.06, 0.94);
        st.targetY = clamp(anchorY + stepDy, 0.06, 0.94);
        st.dirX = newDirX;
        st.dirY = newDirY;
        st.lastWheelAt = now;
        dispatchTouch("Down", st.curX, st.curY, 0);

        st.tickTimer = window.setInterval(() => {
          if (!st.active) {
            if (st.tickTimer !== null) {
              window.clearInterval(st.tickTimer);
              st.tickTimer = null;
            }
            return;
          }
          const remX = st.targetX - st.curX;
          const remY = st.targetY - st.curY;
          const dist = Math.hypot(remX, remY);
          if (dist > 0.003) {
            const ease = 0.42;
            st.curX = dist < 0.01 ? st.targetX : st.curX + remX * ease;
            st.curY = dist < 0.01 ? st.targetY : st.curY + remY * ease;
            dispatchTouch("Move", st.curX, st.curY, 0);
          } else if (performance.now() - st.lastWheelAt >= 75) {
            finishWheelSwipe();
          }
        }, 16);
      } else {
        st.targetX = clamp(st.targetX + stepDx, 0.06, 0.94);
        st.targetY = clamp(st.targetY + stepDy, 0.06, 0.94);
        if (newDirX !== 0) st.dirX = newDirX;
        if (newDirY !== 0) st.dirY = newDirY;
        st.lastWheelAt = now;
      }
    };

    canvas.addEventListener("wheel", onWheel, { passive: false });
    return () => {
      canvas.removeEventListener("wheel", onWheel);
    };
  }, [dispatchTouch, finishWheelSwipe, getNormalizedCoords, inputMode, session.session_id]);

  const handlePointerDown = (e: React.PointerEvent<HTMLCanvasElement>) => {
    unlockAudio();
    finishWheelSwipe();
    focusImeProxy(e.clientX, e.clientY);
    const coords = getNormalizedCoords(e.clientX, e.clientY);
    if (!coords) return;

    e.currentTarget.setPointerCapture(e.pointerId);
    draggingRef.current = true;

    if (inputMode === "touch") {
      if (e.button === 2) {
        void dispatchSystemAction("Back");
        return;
      }
      dispatchTouch("Down", coords.x, coords.y, 0);
    } else {
      void sendMouse(session.session_id, {
        action: "ButtonDown",
        button: mapBrowserButton(e.button),
        x: coords.x,
        y: coords.y,
        delta_x: 0,
        delta_y: 0,
      });
    }
  };

  const handlePointerMove = (e: React.PointerEvent<HTMLCanvasElement>) => {
    const now = performance.now();
    if (now - lastMoveSentRef.current < 12) return;
    lastMoveSentRef.current = now;

    const coords = getNormalizedCoords(e.clientX, e.clientY);
    if (!coords) return;

    if (inputMode === "touch") {
      if (!draggingRef.current) return;
      dispatchTouch("Move", coords.x, coords.y, 0);
    } else {
      void sendMouse(session.session_id, {
        action: "MoveAbs",
        button: "None",
        x: coords.x,
        y: coords.y,
        delta_x: 0,
        delta_y: 0,
      });
    }
  };

  const handlePointerUp = (e: React.PointerEvent<HTMLCanvasElement>) => {
    if (!draggingRef.current && inputMode === "touch") return;
    draggingRef.current = false;
    const coords = getNormalizedCoords(e.clientX, e.clientY);
    if (!coords) return;

    if (inputMode === "touch") {
      if (e.button !== 2) {
        dispatchTouch("Up", coords.x, coords.y, 0);
      }
    } else {
      void sendMouse(session.session_id, {
        action: "ButtonUp",
        button: mapBrowserButton(e.button),
        x: coords.x,
        y: coords.y,
        delta_x: 0,
        delta_y: 0,
      });
    }
  };

  const dispatchTextDirect = useCallback(
    async (text: string) => {
      if (!text) return;
      try {
        if (isGroupBroadcastActive) {
          await broadcastGroupText(groupSessionIds, text);
        } else {
          await sendText(session.session_id, text);
        }
      } catch (err) {
        onNotify("error", t("toast.textInputFailed", { err: String(err) }));
      }
    },
    [groupSessionIds, isGroupBroadcastActive, onNotify, session.session_id, t],
  );

  const handleViewportKeyDown = (e: React.KeyboardEvent<HTMLElement>) => {
    const target = e.target as HTMLElement;
    const isImeProxy = target === imeInputRef.current;
    if (
      !isImeProxy &&
      (target.tagName === "INPUT" || target.tagName === "TEXTAREA" || target.tagName === "SELECT")
    ) {
      return;
    }
    if (
      e.nativeEvent.isComposing ||
      imeComposingRef.current ||
      e.key === "Process" ||
      e.keyCode === 229
    ) {
      return;
    }
    if ((e.ctrlKey || e.metaKey) && e.code === "KeyV") {
      if (isImeProxy) {
        return;
      }
      if (
        session.platform === "Android" &&
        navigator.clipboard &&
        typeof navigator.clipboard.readText === "function"
      ) {
        e.preventDefault();
        void navigator.clipboard
          .readText()
          .then((clip) => {
            if (clip) {
              void dispatchTextDirect(clip);
            }
          })
          .catch(() => undefined);
        return;
      }
    }
    if (
      session.platform === "Android" &&
      e.key.length === 1 &&
      !e.ctrlKey &&
      !e.altKey &&
      !e.metaKey
    ) {
      if (isImeProxy && e.key.charCodeAt(0) > 0x7e) {
        // Let IME / onInput deliver non-ASCII characters cleanly without fighting composition
        return;
      }
      e.preventDefault();
      void dispatchTextDirect(e.key);
      return;
    }
    const hid = webCodeToHid(e.code);
    if (hid === null) return;
    e.preventDefault();
    const keyEvent = {
      action: "Down" as const,
      key_code: hid,
      modifiers: extractKeyModifiers(e),
      repeat: e.repeat,
    };
    if (isGroupBroadcastActive) {
      void broadcastGroupKey(groupSessionIds, keyEvent);
    } else {
      void sendKey(session.session_id, keyEvent);
    }
  };

  const handleViewportKeyUp = (e: React.KeyboardEvent<HTMLElement>) => {
    const target = e.target as HTMLElement;
    const isImeProxy = target === imeInputRef.current;
    if (
      !isImeProxy &&
      (target.tagName === "INPUT" || target.tagName === "TEXTAREA" || target.tagName === "SELECT")
    ) {
      return;
    }
    if (
      e.nativeEvent.isComposing ||
      imeComposingRef.current ||
      e.key === "Process" ||
      e.keyCode === 229
    ) {
      return;
    }
    if ((e.ctrlKey || e.metaKey) && e.code === "KeyV") {
      if (isImeProxy || session.platform === "Android") {
        return;
      }
    }
    if (
      session.platform === "Android" &&
      e.key.length === 1 &&
      !e.ctrlKey &&
      !e.altKey &&
      !e.metaKey
    ) {
      return;
    }
    const hid = webCodeToHid(e.code);
    if (hid === null) return;
    e.preventDefault();
    const keyEvent = {
      action: "Up" as const,
      key_code: hid,
      modifiers: extractKeyModifiers(e),
      repeat: false,
    };
    if (isGroupBroadcastActive) {
      void broadcastGroupKey(groupSessionIds, keyEvent);
    } else {
      void sendKey(session.session_id, keyEvent);
    }
  };

  const handleImeCompositionStart = () => {
    imeComposingRef.current = true;
  };

  const handleImeCompositionEnd = (e: React.CompositionEvent<HTMLTextAreaElement>) => {
    imeComposingRef.current = false;
    const committed = e.data || e.currentTarget.value;
    e.currentTarget.value = "";
    if (committed) {
      lastImeCommitRef.current = { text: committed, at: performance.now() };
      void dispatchTextDirect(committed);
    }
  };

  const handleImeInput = (e: React.FormEvent<HTMLTextAreaElement>) => {
    if (imeComposingRef.current) return;
    const val = e.currentTarget.value;
    if (val) {
      e.currentTarget.value = "";
      const recent = lastImeCommitRef.current;
      if (val === recent.text && performance.now() - recent.at < 80) {
        return;
      }
      void dispatchTextDirect(val);
    }
  };

  const handleImePaste = (e: React.ClipboardEvent<HTMLTextAreaElement>) => {
    e.preventDefault();
    const pasted = e.clipboardData.getData("text/plain");
    if (pasted) {
      void dispatchTextDirect(pasted);
    }
  };

  const dispatchSystemAction = useCallback(
    async (action: SystemActionType) => {
      try {
        if (isGroupBroadcastActive) {
          await broadcastGroupSystemAction(groupSessionIds, action);
        } else {
          await sendSystemAction(session.session_id, action);
        }
        if (action === "ScreenOff") setScreenOff(true);
        if (action === "ScreenOn" || action === "Wake") setScreenOff(false);
      } catch (err) {
        onNotify("error", t("toast.sysActionFailed", { action, err: String(err) }));
      }
    },
    [groupSessionIds, isGroupBroadcastActive, onNotify, session.session_id, t],
  );

  const handleSendText = async () => {
    const trimmed = textInput;
    if (!trimmed) return;
    try {
      if (isGroupBroadcastActive) {
        await broadcastGroupText(groupSessionIds, trimmed);
        onNotify("success", t("toast.groupTextSent", { count: groupSessionIds.length }));
      } else {
        await sendText(session.session_id, trimmed);
      }
      setTextInput("");
    } catch (err) {
      onNotify("error", t("toast.textSendFailed", { err: String(err) }));
    }
  };

  const handleSyncClipboard = async () => {
    try {
      let clipText = textInput.trim();
      if (!clipText && navigator.clipboard && typeof navigator.clipboard.readText === "function") {
        clipText = await navigator.clipboard.readText();
      }
      if (!clipText) {
        onNotify("info", t("toast.clipboardEmpty"));
        return;
      }
      await sendClipboard(session.session_id, clipText);
      onNotify("success", t("toast.clipboardSynced", { name: session.peer_name }));
    } catch (err) {
      onNotify("error", t("toast.clipboardSyncFailed", { err: String(err) }));
    }
  };

  const handleToggleRecording = async () => {
    try {
      if (recording) {
        const res = await stopRecording(session.session_id);
        setRecording(false);
        onNotify("success", t("toast.recordingSaved", { path: res.path }), {
          label: t("toast.openLocation"),
          onClick: () => {
            void openInFileManager(res.path).catch((e) =>
              onNotify("error", t("toast.openFolderFailed", { err: String(e) })),
            );
          },
        });
      } else {
        const res = await startRecording(
          session.session_id,
          localPaths.recordingsDir || undefined,
        );
        setRecording(true);
        onNotify("info", t("toast.recordingStarted", { path: res.path }));
      }
    } catch (err) {
      onNotify("error", t("toast.recordingFailed", { err: String(err) }));
    }
  };

  const handleSnapshot = async () => {
    try {
      const res = await takeSnapshot(
        session.session_id,
        localPaths.snapshotsDir || undefined,
      );
      onNotify(
        "success",
        t("toast.snapshotSaved", { w: res.width, h: res.height, path: res.path }),
        {
          label: t("toast.openLocation"),
          onClick: () => {
            void openInFileManager(res.path).catch((e) =>
              onNotify("error", t("toast.openFolderFailed", { err: String(e) })),
            );
          },
        },
      );
    } catch (err) {
      onNotify("error", t("toast.snapshotFailed", { err: String(err) }));
    }
  };

  const handleApplyStreamConfig = async (next: StreamConfigMsg) => {
    setStreamCfg(next);
    try {
      await updateStreamConfig(session.session_id, next);
      onNotify(
        "success",
        t("toast.qualityUpdated", {
          w: next.width,
          h: next.height,
          fps: next.fps,
          kbps: next.bitrate_kbps,
        }),
      );
      setShowQuality(false);
    } catch (err) {
      onNotify("error", t("toast.qualityFailed", { err: String(err) }));
    }
  };

  const fpsStr = metrics ? metrics.fps.toFixed(1) : "0.0";
  const kbpsStr = metrics ? Math.round(metrics.video_bitrate_kbps).toString() : "0";
  const rttStr = metrics ? metrics.rtt_ms.toFixed(1) : "—";
  const resW = metrics?.width || deviceState.width || session.screen_width;
  const resH = metrics?.height || deviceState.height || session.screen_height;
  const dropped = metrics?.dropped_video_frames ?? 0;

  return (
    <div
      ref={stageRef}
      className={`viewport-card ${isGroupBroadcastActive ? "viewport-group-active" : ""}`}
      tabIndex={0}
      onFocus={(e) => {
        if (e.target === stageRef.current) {
          focusImeProxy();
        }
      }}
      onKeyDown={handleViewportKeyDown}
      onKeyUp={handleViewportKeyUp}
      onClick={() => {
        unlockAudio();
        if (showQuality) setShowQuality(false);
      }}
    >
      {/* Top Viewport Header */}
      <div className="viewport-header">
        <div className="viewport-peer-info">
          <span
            className={`status-dot ${metrics?.connected === false ? "dot-red" : "dot-green"}`}
          />
          <span className="viewport-peer-name">{session.peer_name}</span>
          <span className="badge badge-platform">{session.platform}</span>
          <span className="badge badge-kind">{session.connection_kind}</span>
          {isGroupBroadcastActive && (
            <span className="badge badge-group">{t("group.syncing")}</span>
          )}
          {recording && (
            <span className="badge badge-rec mono">
              REC {String(Math.floor(recordingSec / 60)).padStart(2, "0")}:
              {String(recordingSec % 60).padStart(2, "0")}
            </span>
          )}
        </div>
        <div className="viewport-header-actions">
          <button
            className={`icon-btn ${inputMode === "mouse" ? "active" : ""}`}
            onClick={() => setInputMode(inputMode === "touch" ? "mouse" : "touch")}
            title={inputMode === "touch" ? t("viewport.inputTouch") : t("viewport.inputMouse")}
          >
            {inputMode === "touch" ? (
              <Smartphone size={16} strokeWidth={1.9} />
            ) : (
              <MousePointer2 size={16} strokeWidth={1.9} />
            )}
          </button>
          <button
            className={`icon-btn ${showHud ? "active" : ""}`}
            onClick={() => setShowHud((v) => !v)}
            title={t("viewport.toggleHud")}
          >
            <span className="hud-toggle-label">HUD</span>
          </button>
          <button
            className="icon-btn"
            onClick={() => {
              pipelineRef.current?.reset();
              void requestKeyframe(session.session_id);
            }}
            title={t("viewport.refreshIdr")}
          >
            <RefreshCw size={15} strokeWidth={1.9} />
          </button>
          <button
            className={`icon-btn ${isFullscreen ? "active" : ""}`}
            onClick={() => void handleToggleFullscreen()}
            title={isFullscreen ? t("viewport.exitFullscreen") : t("viewport.fullscreen")}
          >
            {isFullscreen ? (
              <Minimize2 size={15} strokeWidth={1.9} />
            ) : (
              <Maximize2 size={15} strokeWidth={1.9} />
            )}
          </button>
          <button
            className="icon-btn text-rose"
            onClick={() => onDisconnect(session.session_id)}
            title={t("sidebar.disconnect")}
          >
            <X size={16} strokeWidth={2} />
          </button>
        </div>
      </div>

      {/* Canvas Stage + HUD + Overlays */}
      <div ref={viewportStageRef} className="viewport-stage">
        <textarea
          ref={imeInputRef}
          className="ime-capture-input"
          aria-label={t("viewport.imeAria")}
          autoComplete="off"
          autoCorrect="off"
          spellCheck={false}
          onCompositionStart={handleImeCompositionStart}
          onCompositionEnd={handleImeCompositionEnd}
          onInput={handleImeInput}
          onPaste={handleImePaste}
        />
        <canvas
          ref={canvasRef}
          className="viewport-canvas"
          onMouseDown={(e) => {
            // Prevent browser from stealing focus from imeInputRef back to viewport-card[tabIndex=0]
            e.preventDefault();
            focusImeProxy(e.clientX, e.clientY);
          }}
          onPointerDown={handlePointerDown}
          onPointerMove={handlePointerMove}
          onPointerUp={handlePointerUp}
          onPointerCancel={handlePointerUp}
          onContextMenu={(e) => e.preventDefault()}
        />

        {showHud && (
          <div className="perf-hud mono">
            <span className="hud-metric-strong">{fpsStr} FPS</span>
            <span className="hud-sep">·</span>
            <span>{kbpsStr} kbps</span>
            <span className="hud-sep">·</span>
            <span>RTT {rttStr} ms</span>
            <span className="hud-sep">·</span>
            <span>
              {resW}×{resH}
            </span>
            <span className="hud-sep">·</span>
            <span className="hud-codec">{activeCodec}</span>
            <span className="hud-sep">·</span>
            <span>Drop {dropped}</span>
            {session.platform === "Android" && (
              <>
                <span className="hud-sep">·</span>
                <span>BAT {deviceState.battery_pct}%</span>
              </>
            )}
          </div>
        )}

        {decoderStatus !== "decoding" && (
          <div className="viewport-overlay">
            <div className="overlay-box">
              {decoderStatus === "unsupported" ? (
                <>
                  <div className="overlay-title">{t("viewport.webcodecsUnsupported")}</div>
                  <div className="overlay-sub">{t("viewport.webcodecsHint")}</div>
                </>
              ) : decoderStatus === "disconnected" ? (
                <>
                  <div className="overlay-title">{t("viewport.streamDisconnected")}</div>
                  <div className="overlay-sub">{statusError ?? t("viewport.reconnecting")}</div>
                </>
              ) : (
                <>
                  <div className="overlay-title">{t("viewport.waitingKeyframe")}</div>
                  <div className="overlay-sub">
                    {statusError ?? t("viewport.gpuReady", { addr: session.remote_addr })}
                  </div>
                  <button
                    className="btn-primary btn-sm"
                    onClick={() => void requestKeyframe(session.session_id)}
                  >
                    <RefreshCw size={14} strokeWidth={2} />
                    <span>{t("viewport.requestIdr")}</span>
                  </button>
                </>
              )}
            </div>
          </div>
        )}

        {/* Quality Settings Popover */}
        {showQuality && (
          <div
            className="quality-popover"
            onClick={(e) => e.stopPropagation()}
            onKeyDown={(e) => {
              e.stopPropagation();
              if (e.key === "Escape") setShowQuality(false);
            }}
            onKeyUp={(e) => e.stopPropagation()}
          >
            <div className="popover-title">{t("quality.title")}</div>
            <div className="quality-presets">
              <button
                className={`shortcut-pill ${streamCfg.width === 1920 && streamCfg.fps === 60 ? "active" : ""}`}
                onClick={() =>
                  setStreamCfg({ ...streamCfg, width: 1920, height: 1080, fps: 60, bitrate_kbps: 12000 })
                }
              >
                {t("quality.presetUltra")}
              </button>
              <button
                className={`shortcut-pill ${streamCfg.width === 1280 && streamCfg.fps === 60 ? "active" : ""}`}
                onClick={() =>
                  setStreamCfg({ ...streamCfg, width: 1280, height: 720, fps: 60, bitrate_kbps: 6000 })
                }
              >
                {t("quality.presetHd")}
              </button>
              <button
                className={`shortcut-pill ${streamCfg.width === 960 && streamCfg.fps === 30 ? "active" : ""}`}
                onClick={() =>
                  setStreamCfg({ ...streamCfg, width: 960, height: 540, fps: 30, bitrate_kbps: 2400 })
                }
              >
                {t("quality.presetSmooth")}
              </button>
            </div>
            <div className="quality-grid">
              <label>
                <span>{t("quality.resolution")}</span>
                <select
                  value={`${streamCfg.width}x${streamCfg.height}`}
                  onChange={(e) => {
                    const [w, h] = e.target.value.split("x").map(Number);
                    if (w && h) setStreamCfg({ ...streamCfg, width: w, height: h });
                  }}
                >
                  <option value="1920x1080">{t("quality.res1080")}</option>
                  <option value="1080x1920">{t("quality.resPortrait1080")}</option>
                  <option value="1280x720">{t("quality.res720")}</option>
                  <option value="720x1280">{t("quality.resPortrait720")}</option>
                  <option value="960x540">{t("quality.res540")}</option>
                </select>
              </label>
              <label>
                <span>{t("quality.fps")}</span>
                <select
                  value={streamCfg.fps}
                  onChange={(e) => setStreamCfg({ ...streamCfg, fps: Number(e.target.value) })}
                >
                  <option value={60}>60 FPS</option>
                  <option value={30}>30 FPS</option>
                  <option value={15}>15 FPS</option>
                </select>
              </label>
              <label>
                <span>{t("quality.bitrate", { kbps: streamCfg.bitrate_kbps })}</span>
                <input
                  type="range"
                  className="modern-range"
                  min={800}
                  max={12000}
                  step={400}
                  value={streamCfg.bitrate_kbps}
                  onChange={(e) =>
                    setStreamCfg({ ...streamCfg, bitrate_kbps: Number(e.target.value) })
                  }
                />
              </label>
              <label className="checkbox-inline">
                <input
                  type="checkbox"
                  checked={streamCfg.audio_enabled}
                  onChange={(e) =>
                    setStreamCfg({ ...streamCfg, audio_enabled: e.target.checked })
                  }
                />
                <span>{t("quality.enableAudio")}</span>
              </label>
            </div>
            <div className="popover-actions">
              <button className="btn-secondary btn-sm" onClick={() => setShowQuality(false)}>
                {t("quality.cancel")}
              </button>
              <button
                className="btn-primary btn-sm"
                onClick={() => void handleApplyStreamConfig(streamCfg)}
              >
                {t("quality.apply")}
              </button>
            </div>
          </div>
        )}

        {/* Remote File Manager Drawer */}
        {showFiles && (
          <FileManagerDrawer
            sessionId={session.session_id}
            platform={session.platform}
            connectionKind={session.connection_kind}
            downloadDir={localPaths.downloadsDir}
            refreshToken={fileRefreshToken}
            onChangeDownloadDir={onChangeDownloadDir}
            onCurrentPathChange={handleFileManagerPathChange}
            onClose={() => setShowFiles(false)}
            onNotify={onNotify}
          />
        )}
      </div>

      {/* Bottom Commercial Control Toolbar */}
      <div className="viewport-toolbar">
        <div className="toolbar-group">
          <button
            className="tool-btn"
            onClick={() => void dispatchSystemAction("Back")}
            title={t("tool.back")}
          >
            <ArrowLeft size={16} strokeWidth={1.9} />
          </button>
          <button
            className="tool-btn"
            onClick={() => void dispatchSystemAction("Home")}
            title={t("tool.home")}
          >
            <Home size={16} strokeWidth={1.9} />
          </button>
          <button
            className="tool-btn"
            onClick={() =>
              void dispatchSystemAction(
                session.platform === "Windows" ? "WinTaskView" : "Recents",
              )
            }
            title={t("tool.recents")}
          >
            <LayoutGrid size={16} strokeWidth={1.9} />
          </button>
          <button
            className="tool-btn"
            onClick={() => void dispatchSystemAction("Power")}
            title={t("tool.power")}
          >
            <Power size={16} strokeWidth={1.9} />
          </button>
          <button
            className="tool-btn"
            onClick={() => void dispatchSystemAction("VolumeUp")}
            title={t("tool.volUp")}
          >
            <Volume2 size={16} strokeWidth={1.9} />
          </button>
          <button
            className="tool-btn"
            onClick={() => void dispatchSystemAction("VolumeDown")}
            title={t("tool.volDown")}
          >
            <Volume1 size={16} strokeWidth={1.9} />
          </button>
          <button
            className="tool-btn"
            onClick={() => void dispatchSystemAction("Notifications")}
            title={t("tool.notifications")}
          >
            <Bell size={16} strokeWidth={1.9} />
          </button>
          <button
            className={`tool-btn ${screenOff ? "tool-btn-active" : ""}`}
            onClick={() => void dispatchSystemAction(screenOff ? "ScreenOn" : "ScreenOff")}
            title={supportsScreenOff ? t("tool.screenOffSupported") : t("tool.screenOffTry")}
          >
            <MonitorOff size={16} strokeWidth={1.9} />
          </button>
          <button
            className="tool-btn"
            onClick={() => void dispatchSystemAction("Rotate")}
            title={t("tool.rotate")}
          >
            <RotateCw size={16} strokeWidth={1.9} />
          </button>
        </div>

        {!compact && (
          <div className="toolbar-text-box">
            <input
              className="input-sm"
              value={textInput}
              onChange={(e) => setTextInput(e.target.value)}
              onKeyDown={(e) => {
                if (e.key === "Enter" && !e.nativeEvent.isComposing) {
                  void handleSendText();
                }
              }}
              placeholder={t("tool.textPlaceholder")}
            />
            <button
              className="btn-primary btn-sm"
              onClick={() => void handleSendText()}
              title={t("tool.sendText")}
            >
              <Send size={15} strokeWidth={2} />
            </button>
          </div>
        )}

        <div className="toolbar-group">
          <button
            className="tool-btn"
            onClick={() => void handleSnapshot()}
            title={t("tool.snapshot")}
          >
            <Camera size={16} strokeWidth={1.9} />
          </button>
          <button
            className={`tool-btn ${recording ? "tool-btn-rec" : ""}`}
            onClick={() => void handleToggleRecording()}
            title={recording ? t("tool.stopRec") : t("tool.startRec")}
          >
            <Disc size={16} strokeWidth={1.9} />
          </button>
          <button
            className={`tool-btn ${muted ? "tool-btn-warn" : ""}`}
            onClick={() => {
              unlockAudio();
              setMuted((m) => !m);
            }}
            title={muted ? t("tool.unmute") : t("tool.mute")}
          >
            {muted ? (
              <VolumeX size={16} strokeWidth={1.9} />
            ) : (
              <Volume2 size={16} strokeWidth={1.9} />
            )}
          </button>
          <button
            className={`tool-btn ${showQuality ? "tool-btn-active" : ""}`}
            onClick={(e) => {
              e.stopPropagation();
              setShowQuality((v) => !v);
            }}
            title={t("tool.quality")}
          >
            <SlidersHorizontal size={16} strokeWidth={1.9} />
          </button>
          <button
            className="tool-btn"
            onClick={() => void handleSyncClipboard()}
            title={
              lastRemoteClipboard
                ? t("tool.syncClipRecent", { preview: lastRemoteClipboard.slice(0, 24) })
                : t("tool.syncClip")
            }
          >
            <ClipboardCopy size={16} strokeWidth={1.9} />
          </button>
          <button
            className={`tool-btn ${showFiles ? "tool-btn-active" : ""}`}
            onClick={() => setShowFiles((v) => !v)}
            title={t("tool.files")}
          >
            <FolderOpen size={16} strokeWidth={1.9} />
          </button>
        </div>
      </div>
    </div>
  );
};
