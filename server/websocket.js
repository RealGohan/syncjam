import crypto from 'node:crypto';

const WS_MAGIC_GUID = '258EAFA5-E914-47DA-95CA-C5AB0DC85B11';
const MAX_PAYLOAD_BYTES = 256 * 1024;

function encodeFrame(opcode, payloadBuffer = Buffer.alloc(0)) {
  const length = payloadBuffer.length;
  let header;

  if (length < 126) {
    header = Buffer.alloc(2);
    header[0] = 0x80 | opcode;
    header[1] = length;
  } else if (length < 65536) {
    header = Buffer.alloc(4);
    header[0] = 0x80 | opcode;
    header[1] = 126;
    header.writeUInt16BE(length, 2);
  } else {
    header = Buffer.alloc(10);
    header[0] = 0x80 | opcode;
    header[1] = 127;
    header.writeBigUInt64BE(BigInt(length), 2);
  }

  return Buffer.concat([header, payloadBuffer]);
}

/**
 * Lightweight RFC 6455 WebSocket connection wrapper over a Node TCP socket.
 */
export class WebSocketConnection {
  constructor(socket) {
    this.socket = socket;
    this.buffer = Buffer.alloc(0);
    this.fragmentChunks = [];
    this.fragmentOpcode = null;
    this.closed = false;
    this.handlers = {
      message: () => {},
      close: () => {},
    };

    socket.on('data', (chunk) => this.#onData(chunk));
    socket.on('close', () => this.#handleClose());
    socket.on('error', () => this.#handleClose());
  }

  onMessage(handler) {
    this.handlers.message = handler;
  }

  onClose(handler) {
    this.handlers.close = handler;
  }

  sendJson(payload) {
    if (this.closed || this.socket.destroyed) return;
    const data = Buffer.from(JSON.stringify(payload), 'utf8');
    this.socket.write(encodeFrame(0x1, data));
  }

  ping() {
    if (this.closed || this.socket.destroyed) return;
    this.socket.write(encodeFrame(0x9, Buffer.alloc(0)));
  }

  close(code = 1000) {
    if (this.closed) return;
    this.closed = true;
    if (!this.socket.destroyed) {
      const buf = Buffer.alloc(2);
      buf.writeUInt16BE(code, 0);
      this.socket.end(encodeFrame(0x8, buf));
    }
    this.handlers.close();
  }

  #handleClose() {
    if (this.closed) return;
    this.closed = true;
    this.handlers.close();
  }

  #onData(chunk) {
    if (this.closed) return;
    this.buffer = Buffer.concat([this.buffer, chunk]);

    while (this.buffer.length >= 2) {
      const firstByte = this.buffer[0];
      const secondByte = this.buffer[1];
      const fin = (firstByte & 0x80) !== 0;
      const opcode = firstByte & 0x0f;
      const masked = (secondByte & 0x80) !== 0;
      let payloadLen = secondByte & 0x7f;
      let offset = 2;

      if (payloadLen === 126) {
        if (this.buffer.length < offset + 2) return;
        payloadLen = this.buffer.readUInt16BE(offset);
        offset += 2;
      } else if (payloadLen === 127) {
        if (this.buffer.length < offset + 8) return;
        const bigLen = this.buffer.readBigUInt64BE(offset);
        if (bigLen > BigInt(MAX_PAYLOAD_BYTES)) {
          this.close(1009);
          return;
        }
        payloadLen = Number(bigLen);
        offset += 8;
      }

      if (payloadLen > MAX_PAYLOAD_BYTES) {
        this.close(1009);
        return;
      }

      const maskLen = masked ? 4 : 0;
      if (this.buffer.length < offset + maskLen + payloadLen) return;

      const maskKey = masked ? this.buffer.subarray(offset, offset + 4) : null;
      offset += maskLen;

      const payload = Buffer.from(this.buffer.subarray(offset, offset + payloadLen));
      this.buffer = this.buffer.subarray(offset + payloadLen);

      if (maskKey) {
        for (let i = 0; i < payload.length; i += 1) {
          payload[i] ^= maskKey[i % 4];
        }
      }

      this.#dispatchFrame(fin, opcode, payload);
    }
  }

  #dispatchFrame(fin, opcode, payload) {
    if (opcode === 0x8) {
      this.close(1000);
      return;
    }
    if (opcode === 0x9) {
      if (!this.closed && !this.socket.destroyed) {
        this.socket.write(encodeFrame(0xA, payload));
      }
      return;
    }
    if (opcode === 0xA) {
      return;
    }

    if (opcode === 0x1 || opcode === 0x2) {
      if (fin) {
        this.handlers.message(payload.toString('utf8'));
      } else {
        this.fragmentOpcode = opcode;
        this.fragmentChunks = [payload];
      }
      return;
    }

    if (opcode === 0x0 && this.fragmentOpcode !== null) {
      this.fragmentChunks.push(payload);
      const totalBytes = this.fragmentChunks.reduce((sum, part) => sum + part.length, 0);
      if (totalBytes > MAX_PAYLOAD_BYTES) {
        this.close(1009);
        return;
      }
      if (fin) {
        const combined = Buffer.concat(this.fragmentChunks);
        this.fragmentChunks = [];
        this.fragmentOpcode = null;
        this.handlers.message(combined.toString('utf8'));
      }
    }
  }
}

/**
 * Attach WebSocket upgrade handling to an existing Node HTTP server.
 * @param {import('node:http').Server} server
 * @param {(ws: WebSocketConnection, req: import('node:http').IncomingMessage) => void} onConnection
 */
export function attachWebSocketServer(server, onConnection) {
  server.on('upgrade', (req, socket) => {
    const upgradeHeader = String(req.headers.upgrade || '').toLowerCase();
    const key = req.headers['sec-websocket-key'];
    if (upgradeHeader !== 'websocket' || typeof key !== 'string' || !key) {
      socket.write('HTTP/1.1 400 Bad Request\r\n\r\n');
      socket.destroy();
      return;
    }

    const acceptKey = crypto
      .createHash('sha1')
      .update(`${key}${WS_MAGIC_GUID}`)
      .digest('base64');

    const headers = [
      'HTTP/1.1 101 Switching Protocols',
      'Upgrade: websocket',
      'Connection: Upgrade',
      `Sec-WebSocket-Accept: ${acceptKey}`,
      '\r\n',
    ];
    socket.write(headers.join('\r\n'));
    socket.setNoDelay(true);

    const ws = new WebSocketConnection(socket);
    onConnection(ws, req);
  });
}
