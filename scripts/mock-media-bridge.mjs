import crypto from 'node:crypto'
import fs from 'node:fs'
import https from 'node:https'
import os from 'node:os'
import path from 'node:path'
import { fileURLToPath } from 'node:url'

const __dirname = path.dirname(fileURLToPath(import.meta.url))
const PORT = Number(process.env.BRIDGE_PORT || 8765)
const HOST = process.env.BRIDGE_HOST || '0.0.0.0'

const keyPath = path.join(__dirname, '.bridge-key.pem')
const certPath = path.join(__dirname, '.bridge-cert.pem')

const key = fs.readFileSync(keyPath)
const cert = fs.readFileSync(certPath)
const fingerprint = new crypto.X509Certificate(cert).fingerprint256.replace(/:/g, '').toLowerCase()

const playlist = [
  {
    title: '晴天',
    artist: '周杰伦',
    coverSvg: `<svg xmlns="http://www.w3.org/2000/svg" width="84" height="84" viewBox="0 0 84 84"><rect width="84" height="84" rx="14" fill="#1D4D6B"/><circle cx="60" cy="24" r="13" fill="#FFD166"/><path d="M0 62Q24 44 48 56T84 52V84H0Z" fill="#2A8C7D"/><path d="M0 70Q30 58 60 68T84 64V84H0Z" fill="#17594D"/></svg>`,
  },
  {
    title: '夜曲',
    artist: '周杰伦',
    coverSvg: `<svg xmlns="http://www.w3.org/2000/svg" width="84" height="84" viewBox="0 0 84 84"><rect width="84" height="84" rx="14" fill="#151B36"/><circle cx="54" cy="24" r="12" fill="#E9ECEF"/><circle cx="59" cy="21" r="10" fill="#151B36"/><circle cx="22" cy="22" r="2" fill="#A5D8FF"/><circle cx="34" cy="15" r="1.5" fill="#A5D8FF"/><rect x="14" y="54" width="56" height="18" rx="4" fill="#E9ECEF"/><rect x="22" y="54" width="6" height="11" rx="1" fill="#1E2749"/><rect x="33" y="54" width="6" height="11" rx="1" fill="#1E2749"/><rect x="47" y="54" width="6" height="11" rx="1" fill="#1E2749"/><rect x="58" y="54" width="6" height="11" rx="1" fill="#1E2749"/></svg>`,
  },
  {
    title: '起风了',
    artist: '买辣椒也用券',
    coverSvg: `<svg xmlns="http://www.w3.org/2000/svg" width="84" height="84" viewBox="0 0 84 84"><rect width="84" height="84" rx="14" fill="#163E3B"/><path d="M12 34C24 24 40 24 52 34C60 40 68 38 74 32" fill="none" stroke="#6FF0C2" stroke-width="3.5" stroke-linecap="round"/><path d="M10 48C26 38 42 40 56 48C64 52 70 50 76 46" fill="none" stroke="#9CEBD0" stroke-width="3" stroke-linecap="round"/><path d="M18 62C30 56 46 56 60 62" fill="none" stroke="#45B596" stroke-width="2.5" stroke-linecap="round"/></svg>`,
  },
  {
    title: 'Bohemian Rhapsody',
    artist: 'Queen',
    coverSvg: `<svg xmlns="http://www.w3.org/2000/svg" width="84" height="84" viewBox="0 0 84 84"><rect width="84" height="84" rx="14" fill="#2A1438"/><circle cx="42" cy="42" r="27" fill="#13091A" stroke="#D9A441" stroke-width="2.5"/><circle cx="42" cy="42" r="18" fill="none" stroke="#6A2E8A" stroke-width="1.5"/><circle cx="42" cy="42" r="9" fill="#D9A441"/><circle cx="42" cy="42" r="3" fill="#13091A"/></svg>`,
  },
]

let index = 0
let playing = true
const clients = new Set()

function currentStatus() {
  const track = playlist[index]
  return {
    type: 'status',
    title: track.title,
    artist: track.artist,
    coverSvg: track.coverSvg,
    playing,
    index,
    total: playlist.length,
  }
}

function encodeWsFrame(opcode, payloadBuf) {
  const len = payloadBuf.length
  let header
  if (len < 126) {
    header = Buffer.from([0x80 | opcode, len])
  } else if (len < 65536) {
    header = Buffer.alloc(4)
    header[0] = 0x80 | opcode
    header[1] = 126
    header.writeUInt16BE(len, 2)
  } else {
    header = Buffer.alloc(10)
    header[0] = 0x80 | opcode
    header[1] = 127
    header.writeBigUInt64BE(BigInt(len), 2)
  }
  return Buffer.concat([header, payloadBuf])
}

function sendJson(socket, obj) {
  if (socket.destroyed) return
  const payload = Buffer.from(JSON.stringify(obj), 'utf8')
  socket.write(encodeWsFrame(0x1, payload))
}

function broadcastStatus() {
  const status = currentStatus()
  for (const socket of clients) {
    sendJson(socket, status)
  }
}

function handleAction(action) {
  const ts = new Date().toLocaleTimeString()
  if (action === 'play') {
    playing = true
  } else if (action === 'pause') {
    playing = false
  } else if (action === 'toggle') {
    playing = !playing
  } else if (action === 'next') {
    index = (index + 1) % playlist.length
    playing = true
  } else if (action === 'previous') {
    index = (index - 1 + playlist.length) % playlist.length
    playing = true
  }
  const status = currentStatus()
  console.log(`[${ts}] ACTION ${action} -> ${status.title} - ${status.artist} (playing=${status.playing})`)
  broadcastStatus()
}

function attachWsHandlers(socket) {
  let buffer = Buffer.alloc(0)
  clients.add(socket)
  const ts = new Date().toLocaleTimeString()
  console.log(`[${ts}] WSS client connected (total=${clients.size})`)
  sendJson(socket, currentStatus())

  socket.on('data', chunk => {
    buffer = Buffer.concat([buffer, chunk])
    while (buffer.length >= 2) {
      const b0 = buffer[0]
      const b1 = buffer[1]
      const opcode = b0 & 0x0f
      const masked = (b1 & 0x80) !== 0
      let payloadLen = b1 & 0x7f
      let offset = 2

      if (payloadLen === 126) {
        if (buffer.length < 4) return
        payloadLen = buffer.readUInt16BE(2)
        offset = 4
      } else if (payloadLen === 127) {
        if (buffer.length < 10) return
        payloadLen = Number(buffer.readBigUInt64BE(2))
        offset = 10
      }

      const maskLen = masked ? 4 : 0
      if (buffer.length < offset + maskLen + payloadLen) return

      const maskKey = masked ? buffer.subarray(offset, offset + 4) : null
      offset += maskLen
      const payload = Buffer.from(buffer.subarray(offset, offset + payloadLen))
      buffer = buffer.subarray(offset + payloadLen)

      if (maskKey) {
        for (let i = 0; i < payload.length; i++) {
          payload[i] ^= maskKey[i % 4]
        }
      }

      if (opcode === 0x8) {
        // Close
        socket.end(encodeWsFrame(0x8, Buffer.alloc(0)))
        return
      }
      if (opcode === 0x9) {
        // Ping -> Pong
        socket.write(encodeWsFrame(0xa, payload))
        continue
      }
      if (opcode === 0x1) {
        const text = payload.toString('utf8')
        try {
          const msg = JSON.parse(text)
          if (msg.type === 'action' && typeof msg.action === 'string') {
            handleAction(msg.action)
          } else if (msg.type === 'status') {
            sendJson(socket, currentStatus())
          }
        } catch (err) {
          console.warn(`[mock-media-bridge] invalid JSON message: ${text}`, err)
        }
      }
    }
  })

  const cleanup = () => {
    clients.delete(socket)
    console.log(`[${new Date().toLocaleTimeString()}] WSS client disconnected (total=${clients.size})`)
  }
  socket.on('close', cleanup)
  socket.on('error', cleanup)
}

const server = https.createServer({ key, cert }, (req, res) => {
  res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8' })
  res.end(JSON.stringify(currentStatus()))
})

server.on('upgrade', (req, socket) => {
  const wsKey = req.headers['sec-websocket-key']
  if (!wsKey) {
    socket.destroy()
    return
  }
  const accept = crypto
    .createHash('sha1')
    .update(wsKey + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11')
    .digest('base64')

  const headers = [
    'HTTP/1.1 101 Switching Protocols',
    'Upgrade: websocket',
    'Connection: Upgrade',
    `Sec-WebSocket-Accept: ${accept}`,
    '\r\n',
  ]
  socket.write(headers.join('\r\n'))
  attachWsHandlers(socket)
})

function detectLanIp() {
  const ifaces = os.networkInterfaces()
  for (const entries of Object.values(ifaces)) {
    for (const info of entries || []) {
      if (info.family === 'IPv4' && !info.internal) {
        return info.address
      }
    }
  }
  return '127.0.0.1'
}

server.listen(PORT, HOST, () => {
  const init = currentStatus()
  const displayIp = process.env.BRIDGE_PUBLIC_HOST || detectLanIp()
  console.log(`[mock-media-bridge] WSS listening on wss://${displayIp}:${PORT}/media`)
  console.log(`[mock-media-bridge] SHA-256 fingerprint: ${fingerprint}`)
  console.log(`[mock-media-bridge] initial track: ${init.title} - ${init.artist} (playing=${init.playing})`)
})
