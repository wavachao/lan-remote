use bytes::{BufMut, Bytes, BytesMut};

use crate::error::ProtoError;
use crate::types::{
    AudioCodec, AudioFrameMsg, AuthChallengeMsg, AuthMode, AuthResponseMsg, AuthResultMsg,
    ClipboardSyncMsg, DeviceStateMsg, DisconnectMsg, FRAME_HEADER_LEN, FRAME_MAGIC, FileDirection,
    FileEntry, FileListReqMsg, FileListRespMsg, FileOpReqMsg, FileOpRespMsg, FileOpType,
    FileTransferAckMsg, FileTransferChunkMsg, FileTransferDoneMsg, FileTransferInitMsg, Frame,
    FrameHeader, HelloMsg, KeyAction, KeyEventMsg, MAX_PAYLOAD_LEN, Message, MessageType,
    MouseAction, MouseButton, MouseEventMsg, PROTOCOL_VERSION, PingMsg, Platform, PongMsg,
    Priority, RequestKeyframeMsg, StreamConfigMsg, SystemActionMsg, SystemActionType, TextInputMsg,
    TouchAction, TouchEventMsg, VideoCodec, VideoFrameMsg,
};

/// Safe big-endian reader over a byte slice.
struct Reader<'a> {
    buf: &'a [u8],
    pos: usize,
}

impl<'a> Reader<'a> {
    fn new(buf: &'a [u8]) -> Self {
        Self { buf, pos: 0 }
    }

    fn remaining(&self) -> usize {
        self.buf.len().saturating_sub(self.pos)
    }

    fn take(&mut self, n: usize) -> Result<&'a [u8], ProtoError> {
        if self.remaining() < n {
            return Err(ProtoError::UnexpectedEof {
                needed: n,
                remaining: self.remaining(),
            });
        }
        let start = self.pos;
        self.pos += n;
        Ok(&self.buf[start..self.pos])
    }

    fn u8(&mut self) -> Result<u8, ProtoError> {
        let s = self.take(1)?;
        Ok(s[0])
    }

    fn bool(&mut self) -> Result<bool, ProtoError> {
        match self.u8()? {
            0 => Ok(false),
            1 => Ok(true),
            other => Err(ProtoError::InvalidBool(other)),
        }
    }

    fn u16(&mut self) -> Result<u16, ProtoError> {
        let s = self.take(2)?;
        Ok(u16::from_be_bytes([s[0], s[1]]))
    }

    fn u32(&mut self) -> Result<u32, ProtoError> {
        let s = self.take(4)?;
        Ok(u32::from_be_bytes([s[0], s[1], s[2], s[3]]))
    }

    fn i32(&mut self) -> Result<i32, ProtoError> {
        let s = self.take(4)?;
        Ok(i32::from_be_bytes([s[0], s[1], s[2], s[3]]))
    }

    fn u64(&mut self) -> Result<u64, ProtoError> {
        let s = self.take(8)?;
        Ok(u64::from_be_bytes([
            s[0], s[1], s[2], s[3], s[4], s[5], s[6], s[7],
        ]))
    }

    fn f32(&mut self) -> Result<f32, ProtoError> {
        let s = self.take(4)?;
        Ok(f32::from_be_bytes([s[0], s[1], s[2], s[3]]))
    }

    fn array32(&mut self) -> Result<[u8; 32], ProtoError> {
        let s = self.take(32)?;
        let mut out = [0u8; 32];
        out.copy_from_slice(s);
        Ok(out)
    }

    fn bytes(&mut self) -> Result<Bytes, ProtoError> {
        let len = self.u32()? as usize;
        if len > MAX_PAYLOAD_LEN {
            return Err(ProtoError::PayloadTooLarge(len, MAX_PAYLOAD_LEN));
        }
        let s = self.take(len)?;
        Ok(Bytes::copy_from_slice(s))
    }

    fn string(&mut self) -> Result<String, ProtoError> {
        let len = self.u32()? as usize;
        if len > MAX_PAYLOAD_LEN {
            return Err(ProtoError::PayloadTooLarge(len, MAX_PAYLOAD_LEN));
        }
        let s = self.take(len)?;
        std::str::from_utf8(s)
            .map(ToOwned::to_owned)
            .map_err(|_| ProtoError::InvalidUtf8)
    }

    fn finish(self) -> Result<(), ProtoError> {
        if self.remaining() != 0 {
            return Err(ProtoError::TrailingBytes(self.remaining()));
        }
        Ok(())
    }
}

fn put_bytes(buf: &mut BytesMut, data: &[u8]) -> Result<(), ProtoError> {
    if data.len() > MAX_PAYLOAD_LEN {
        return Err(ProtoError::PayloadTooLarge(data.len(), MAX_PAYLOAD_LEN));
    }
    buf.put_u32(data.len() as u32);
    buf.put_slice(data);
    Ok(())
}

fn put_str(buf: &mut BytesMut, s: &str) -> Result<(), ProtoError> {
    put_bytes(buf, s.as_bytes())
}

fn validate_finite(val: f32, field: &'static str) -> Result<f32, ProtoError> {
    if !val.is_finite() {
        return Err(ProtoError::InvalidCoordinate(field));
    }
    Ok(val)
}

fn validate_norm(val: f32, field: &'static str) -> Result<f32, ProtoError> {
    if !val.is_finite() {
        return Err(ProtoError::InvalidCoordinate(field));
    }
    Ok(val.clamp(0.0, 1.0))
}

/// Decode the 14-byte fixed frame header.
pub fn decode_header(header_bytes: &[u8; FRAME_HEADER_LEN]) -> Result<FrameHeader, ProtoError> {
    if header_bytes[0] != FRAME_MAGIC[0] || header_bytes[1] != FRAME_MAGIC[1] {
        return Err(ProtoError::InvalidMagic(header_bytes[0], header_bytes[1]));
    }
    let version = header_bytes[2];
    if version != PROTOCOL_VERSION {
        return Err(ProtoError::UnsupportedVersion(version));
    }
    let flags = header_bytes[3];
    let priority = Priority::try_from(header_bytes[4])?;
    let msg_type = MessageType::try_from(header_bytes[5])?;
    let seq = u32::from_be_bytes([
        header_bytes[6],
        header_bytes[7],
        header_bytes[8],
        header_bytes[9],
    ]);
    let payload_len = u32::from_be_bytes([
        header_bytes[10],
        header_bytes[11],
        header_bytes[12],
        header_bytes[13],
    ]);
    if (payload_len as usize) > MAX_PAYLOAD_LEN {
        return Err(ProtoError::PayloadTooLarge(
            payload_len as usize,
            MAX_PAYLOAD_LEN,
        ));
    }
    Ok(FrameHeader {
        version,
        flags,
        priority,
        msg_type,
        seq,
        payload_len,
    })
}

/// Encode a complete frame (14-byte header + payload) into `Bytes`.
pub fn encode_frame(frame: &Frame) -> Result<Bytes, ProtoError> {
    let mut payload = BytesMut::with_capacity(128);
    encode_payload(&frame.message, &mut payload)?;
    if payload.len() > MAX_PAYLOAD_LEN {
        return Err(ProtoError::PayloadTooLarge(payload.len(), MAX_PAYLOAD_LEN));
    }
    let mut out = BytesMut::with_capacity(FRAME_HEADER_LEN + payload.len());
    out.put_slice(&FRAME_MAGIC);
    out.put_u8(PROTOCOL_VERSION);
    out.put_u8(frame.flags);
    out.put_u8(frame.message.priority() as u8);
    out.put_u8(frame.message.msg_type() as u8);
    out.put_u32(frame.seq);
    out.put_u32(payload.len() as u32);
    out.put_slice(&payload);
    Ok(out.freeze())
}

/// Decode a complete frame from a full wire buffer.
pub fn decode_frame(buf: &[u8]) -> Result<Frame, ProtoError> {
    if buf.len() < FRAME_HEADER_LEN {
        return Err(ProtoError::UnexpectedEof {
            needed: FRAME_HEADER_LEN,
            remaining: buf.len(),
        });
    }
    let mut hdr_arr = [0u8; FRAME_HEADER_LEN];
    hdr_arr.copy_from_slice(&buf[..FRAME_HEADER_LEN]);
    let header = decode_header(&hdr_arr)?;
    let expected_total = FRAME_HEADER_LEN + header.payload_len as usize;
    if buf.len() < expected_total {
        return Err(ProtoError::UnexpectedEof {
            needed: expected_total,
            remaining: buf.len(),
        });
    }
    if buf.len() > expected_total {
        return Err(ProtoError::TrailingBytes(buf.len() - expected_total));
    }
    let message = decode_payload(header.msg_type, &buf[FRAME_HEADER_LEN..expected_total])?;
    Ok(Frame {
        seq: header.seq,
        flags: header.flags,
        message,
    })
}

/// Encode just the payload of a [`Message`].
pub fn encode_payload(msg: &Message, buf: &mut BytesMut) -> Result<(), ProtoError> {
    match msg {
        Message::Hello(m) => {
            buf.put_u8(m.protocol_version);
            put_str(buf, &m.device_id)?;
            put_str(buf, &m.device_name)?;
            buf.put_u8(m.platform as u8);
            buf.put_u8(m.role_flags);
            buf.put_u32(m.capabilities);
            buf.put_u32(m.screen_width);
            buf.put_u32(m.screen_height);
            buf.put_u16(m.rotation);
            put_str(buf, &m.cert_fingerprint)?;
        }
        Message::AuthChallenge(m) => {
            buf.put_slice(&m.nonce);
            buf.put_u8(u8::from(m.require_pin));
        }
        Message::AuthResponse(m) => {
            buf.put_u8(m.auth_mode as u8);
            buf.put_slice(&m.hmac_sha256);
            put_str(buf, &m.client_device_id)?;
            put_str(buf, &m.client_name)?;
        }
        Message::AuthResult(m) => {
            buf.put_u8(u8::from(m.accepted));
            put_str(buf, &m.reason)?;
            buf.put_u64(m.session_id);
            buf.put_u32(m.granted_capabilities);
            buf.put_slice(&m.session_token);
        }
        Message::Ping(m) => {
            buf.put_u64(m.client_timestamp_us);
        }
        Message::Pong(m) => {
            buf.put_u64(m.client_timestamp_us);
            buf.put_u64(m.server_timestamp_us);
        }
        Message::StreamConfig(m) => {
            buf.put_u8(m.codec as u8);
            buf.put_u32(m.width);
            buf.put_u32(m.height);
            buf.put_u16(m.fps);
            buf.put_u32(m.bitrate_kbps);
            buf.put_u8(u8::from(m.audio_enabled));
            buf.put_u8(m.rotation_lock);
        }
        Message::RequestKeyframe(m) => {
            buf.put_u8(m.reason);
        }
        Message::DeviceState(m) => {
            buf.put_u32(m.width);
            buf.put_u32(m.height);
            buf.put_u16(m.rotation);
            buf.put_u8(u8::from(m.screen_on));
            buf.put_u8(m.battery_pct);
        }
        Message::Disconnect(m) => {
            buf.put_u16(m.code);
            put_str(buf, &m.reason)?;
        }
        Message::VideoFrame(m) => {
            buf.put_u8(m.codec as u8);
            buf.put_u8(m.frame_flags);
            buf.put_u64(m.pts_us);
            buf.put_u32(m.width);
            buf.put_u32(m.height);
            buf.put_u16(m.rotation);
            put_bytes(buf, &m.data)?;
        }
        Message::AudioFrame(m) => {
            buf.put_u8(m.codec as u8);
            buf.put_u32(m.sample_rate);
            buf.put_u8(m.channels);
            buf.put_u64(m.pts_us);
            put_bytes(buf, &m.data)?;
        }
        Message::TouchEvent(m) => {
            let x = validate_norm(m.x_norm, "TouchEvent.x_norm")?;
            let y = validate_norm(m.y_norm, "TouchEvent.y_norm")?;
            let p = validate_norm(m.pressure, "TouchEvent.pressure")?;
            buf.put_u8(m.action as u8);
            buf.put_u32(m.pointer_id);
            buf.put_f32(x);
            buf.put_f32(y);
            buf.put_f32(p);
            buf.put_u32(m.screen_w);
            buf.put_u32(m.screen_h);
        }
        Message::MouseEvent(m) => {
            let x = validate_finite(m.x, "MouseEvent.x")?;
            let y = validate_finite(m.y, "MouseEvent.y")?;
            buf.put_u8(m.action as u8);
            buf.put_u8(m.button as u8);
            buf.put_f32(x);
            buf.put_f32(y);
            buf.put_i32(m.delta_x);
            buf.put_i32(m.delta_y);
        }
        Message::KeyEvent(m) => {
            buf.put_u8(m.action as u8);
            buf.put_u32(m.key_code);
            buf.put_u16(m.modifiers);
            buf.put_u8(u8::from(m.repeat));
        }
        Message::TextInput(m) => {
            put_str(buf, &m.text)?;
        }
        Message::SystemAction(m) => {
            buf.put_u8(m.action as u8);
        }
        Message::ClipboardSync(m) => {
            put_str(buf, &m.origin_id)?;
            buf.put_slice(&m.content_hash);
            put_str(buf, &m.text)?;
        }
        Message::FileListReq(m) => {
            buf.put_u32(m.req_id);
            put_str(buf, &m.path)?;
        }
        Message::FileListResp(m) => {
            buf.put_u32(m.req_id);
            buf.put_u8(u8::from(m.ok));
            put_str(buf, &m.error)?;
            buf.put_u32(m.entries.len() as u32);
            for entry in &m.entries {
                put_str(buf, &entry.name)?;
                buf.put_u8(u8::from(entry.is_dir));
                buf.put_u64(entry.size);
                buf.put_u64(entry.modified_ms);
            }
        }
        Message::FileTransferInit(m) => {
            buf.put_u64(m.transfer_id);
            buf.put_u8(m.direction as u8);
            put_str(buf, &m.remote_path)?;
            buf.put_u64(m.total_size);
            buf.put_u64(m.offset);
            buf.put_slice(&m.sha256);
        }
        Message::FileTransferAck(m) => {
            buf.put_u64(m.transfer_id);
            buf.put_u8(u8::from(m.accepted));
            buf.put_u64(m.resume_offset);
            put_str(buf, &m.error)?;
        }
        Message::FileTransferChunk(m) => {
            buf.put_u64(m.transfer_id);
            buf.put_u64(m.offset);
            buf.put_u8(u8::from(m.is_last));
            put_bytes(buf, &m.data)?;
        }
        Message::FileTransferDone(m) => {
            buf.put_u64(m.transfer_id);
            buf.put_u8(u8::from(m.ok));
            buf.put_slice(&m.sha256);
            put_str(buf, &m.error)?;
        }
        Message::FileOpReq(m) => {
            buf.put_u32(m.req_id);
            buf.put_u8(m.op as u8);
            put_str(buf, &m.path)?;
        }
        Message::FileOpResp(m) => {
            buf.put_u32(m.req_id);
            buf.put_u8(u8::from(m.ok));
            put_str(buf, &m.error)?;
        }
    }
    Ok(())
}

/// Decode a message payload given its [`MessageType`].
pub fn decode_payload(msg_type: MessageType, payload: &[u8]) -> Result<Message, ProtoError> {
    let mut r = Reader::new(payload);
    let msg = match msg_type {
        MessageType::Hello => Message::Hello(HelloMsg {
            protocol_version: r.u8()?,
            device_id: r.string()?,
            device_name: r.string()?,
            platform: Platform::try_from(r.u8()?)?,
            role_flags: r.u8()?,
            capabilities: r.u32()?,
            screen_width: r.u32()?,
            screen_height: r.u32()?,
            rotation: r.u16()?,
            cert_fingerprint: r.string()?,
        }),
        MessageType::AuthChallenge => Message::AuthChallenge(AuthChallengeMsg {
            nonce: r.array32()?,
            require_pin: r.bool()?,
        }),
        MessageType::AuthResponse => Message::AuthResponse(AuthResponseMsg {
            auth_mode: AuthMode::try_from(r.u8()?)?,
            hmac_sha256: r.array32()?,
            client_device_id: r.string()?,
            client_name: r.string()?,
        }),
        MessageType::AuthResult => Message::AuthResult(AuthResultMsg {
            accepted: r.bool()?,
            reason: r.string()?,
            session_id: r.u64()?,
            granted_capabilities: r.u32()?,
            session_token: r.array32()?,
        }),
        MessageType::Ping => Message::Ping(PingMsg {
            client_timestamp_us: r.u64()?,
        }),
        MessageType::Pong => Message::Pong(PongMsg {
            client_timestamp_us: r.u64()?,
            server_timestamp_us: r.u64()?,
        }),
        MessageType::StreamConfig => Message::StreamConfig(StreamConfigMsg {
            codec: VideoCodec::try_from(r.u8()?)?,
            width: r.u32()?,
            height: r.u32()?,
            fps: r.u16()?,
            bitrate_kbps: r.u32()?,
            audio_enabled: r.bool()?,
            rotation_lock: r.u8()?,
        }),
        MessageType::RequestKeyframe => {
            Message::RequestKeyframe(RequestKeyframeMsg { reason: r.u8()? })
        }
        MessageType::DeviceState => Message::DeviceState(DeviceStateMsg {
            width: r.u32()?,
            height: r.u32()?,
            rotation: r.u16()?,
            screen_on: r.bool()?,
            battery_pct: r.u8()?,
        }),
        MessageType::Disconnect => Message::Disconnect(DisconnectMsg {
            code: r.u16()?,
            reason: r.string()?,
        }),
        MessageType::VideoFrame => Message::VideoFrame(VideoFrameMsg {
            codec: VideoCodec::try_from(r.u8()?)?,
            frame_flags: r.u8()?,
            pts_us: r.u64()?,
            width: r.u32()?,
            height: r.u32()?,
            rotation: r.u16()?,
            data: r.bytes()?,
        }),
        MessageType::AudioFrame => Message::AudioFrame(AudioFrameMsg {
            codec: AudioCodec::try_from(r.u8()?)?,
            sample_rate: r.u32()?,
            channels: r.u8()?,
            pts_us: r.u64()?,
            data: r.bytes()?,
        }),
        MessageType::TouchEvent => {
            let action = TouchAction::try_from(r.u8()?)?;
            let pointer_id = r.u32()?;
            let x_norm = validate_norm(r.f32()?, "TouchEvent.x_norm")?;
            let y_norm = validate_norm(r.f32()?, "TouchEvent.y_norm")?;
            let pressure = validate_norm(r.f32()?, "TouchEvent.pressure")?;
            let screen_w = r.u32()?;
            let screen_h = r.u32()?;
            Message::TouchEvent(TouchEventMsg {
                action,
                pointer_id,
                x_norm,
                y_norm,
                pressure,
                screen_w,
                screen_h,
            })
        }
        MessageType::MouseEvent => {
            let action = MouseAction::try_from(r.u8()?)?;
            let button = MouseButton::try_from(r.u8()?)?;
            let x = validate_finite(r.f32()?, "MouseEvent.x")?;
            let y = validate_finite(r.f32()?, "MouseEvent.y")?;
            let delta_x = r.i32()?;
            let delta_y = r.i32()?;
            Message::MouseEvent(MouseEventMsg {
                action,
                button,
                x,
                y,
                delta_x,
                delta_y,
            })
        }
        MessageType::KeyEvent => Message::KeyEvent(KeyEventMsg {
            action: KeyAction::try_from(r.u8()?)?,
            key_code: r.u32()?,
            modifiers: r.u16()?,
            repeat: r.bool()?,
        }),
        MessageType::TextInput => Message::TextInput(TextInputMsg { text: r.string()? }),
        MessageType::SystemAction => Message::SystemAction(SystemActionMsg {
            action: SystemActionType::try_from(r.u8()?)?,
        }),
        MessageType::ClipboardSync => Message::ClipboardSync(ClipboardSyncMsg {
            origin_id: r.string()?,
            content_hash: r.array32()?,
            text: r.string()?,
        }),
        MessageType::FileListReq => Message::FileListReq(FileListReqMsg {
            req_id: r.u32()?,
            path: r.string()?,
        }),
        MessageType::FileListResp => {
            let req_id = r.u32()?;
            let ok = r.bool()?;
            let error = r.string()?;
            let count = r.u32()? as usize;
            // Each entry takes at least 4 (name len) + 1 (is_dir) + 8 + 8 = 21 bytes
            if count > r.remaining() / 21 {
                return Err(ProtoError::UnexpectedEof {
                    needed: count.saturating_mul(21),
                    remaining: r.remaining(),
                });
            }
            let mut entries = Vec::with_capacity(count);
            for _ in 0..count {
                entries.push(FileEntry {
                    name: r.string()?,
                    is_dir: r.bool()?,
                    size: r.u64()?,
                    modified_ms: r.u64()?,
                });
            }
            Message::FileListResp(FileListRespMsg {
                req_id,
                ok,
                error,
                entries,
            })
        }
        MessageType::FileTransferInit => Message::FileTransferInit(FileTransferInitMsg {
            transfer_id: r.u64()?,
            direction: FileDirection::try_from(r.u8()?)?,
            remote_path: r.string()?,
            total_size: r.u64()?,
            offset: r.u64()?,
            sha256: r.array32()?,
        }),
        MessageType::FileTransferAck => Message::FileTransferAck(FileTransferAckMsg {
            transfer_id: r.u64()?,
            accepted: r.bool()?,
            resume_offset: r.u64()?,
            error: r.string()?,
        }),
        MessageType::FileTransferChunk => Message::FileTransferChunk(FileTransferChunkMsg {
            transfer_id: r.u64()?,
            offset: r.u64()?,
            is_last: r.bool()?,
            data: r.bytes()?,
        }),
        MessageType::FileTransferDone => Message::FileTransferDone(FileTransferDoneMsg {
            transfer_id: r.u64()?,
            ok: r.bool()?,
            sha256: r.array32()?,
            error: r.string()?,
        }),
        MessageType::FileOpReq => Message::FileOpReq(FileOpReqMsg {
            req_id: r.u32()?,
            op: FileOpType::try_from(r.u8()?)?,
            path: r.string()?,
        }),
        MessageType::FileOpResp => Message::FileOpResp(FileOpRespMsg {
            req_id: r.u32()?,
            ok: r.bool()?,
            error: r.string()?,
        }),
    };
    r.finish()?;
    Ok(msg)
}
