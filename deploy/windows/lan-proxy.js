#!/usr/bin/env node
/**
 * AI 研发中枢 —— 局域网访问网关（Windows 侧）
 *
 * 为什么需要这个东西：
 *   WSL 跑在 mirrored 网络模式下，Hyper-V 防火墙默认只放行 ICMP 与 mDNS，
 *   所有 TCP 入站都被挡住。开一条规则需要管理员权限，而本项目不假定运维
 *   一定能提权。Windows 自己起的监听器则不受这道限制（Hyper-V 防火墙只管
 *   虚拟机侧入站），所以在这里做一层转发，把局域网请求送进 WSL。
 *
 * 做什么：
 *   1. 把 frontend/dist 当静态站点发（SPA，找不到文件就回 index.html）
 *   2. /api/* 与 /v1/* 转发到后端 127.0.0.1:18080，SSE 不缓冲
 *
 * 不做的事：
 *   不解析业务、不缓存接口响应、不改任何 header 语义 —— 它只是搬运工。
 *   任何"顺手优化"都会让线上表现和本地不一致，排查时多一层怀疑对象。
 */
'use strict'

const http = require('node:http')
const fs = require('node:fs')
const path = require('node:path')
const { pipeline } = require('node:stream')

// ---------- 配置（全部可用环境变量覆盖） ----------
const PORT = Number(process.env.LAN_PORT || 18800)
const BIND = process.env.LAN_BIND || '0.0.0.0'
const BACKEND_HOST = process.env.HUB_BACKEND_HOST || '127.0.0.1'
const BACKEND_PORT = Number(process.env.HUB_BACKEND_PORT || 18080)
const DIST = process.env.FE_DIST || String.raw`\\wsl.localhost\Ubuntu-24.04\home\wangchong\projects\ai-development-hub\frontend\dist`
const LOG = process.env.LAN_LOG || ''

const MIME = {
  '.html': 'text/html; charset=utf-8',
  '.js': 'text/javascript; charset=utf-8',
  '.mjs': 'text/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.jpg': 'image/jpeg',
  '.jpeg': 'image/jpeg',
  '.gif': 'image/gif',
  '.webp': 'image/webp',
  '.ico': 'image/x-icon',
  '.woff': 'font/woff',
  '.woff2': 'font/woff2',
  '.ttf': 'font/ttf',
  '.map': 'application/json; charset=utf-8',
  '.txt': 'text/plain; charset=utf-8',
  '.md': 'text/markdown; charset=utf-8'
}

function log(...args) {
  const line = `[${new Date().toISOString()}] ${args.join(' ')}`
  console.log(line)
  if (LOG) {
    try {
      fs.appendFileSync(LOG, line + '\n')
    } catch {
      /* 日志写不进去不该影响转发 */
    }
  }
}

/** 只代理这两类前缀，其余一律当静态资源 —— 加白名单防止把 /actuator 之类意外暴露 */
function isApiPath(p) {
  return p.startsWith('/api/') || p === '/api' || p.startsWith('/v1/') || p === '/v1'
}

function proxy(req, res) {
  const headers = { ...req.headers }
  // 让后端看到真实来源，而不是「局域网上某台机器」；不覆盖已有的 XFF
  const remote = req.socket.remoteAddress || ''
  headers['x-forwarded-for'] = headers['x-forwarded-for']
    ? `${headers['x-forwarded-for']}, ${remote}`
    : remote
  headers['x-forwarded-host'] = headers.host || ''
  headers['x-forwarded-proto'] = 'http'
  // host 必须是后端自己认的，否则虚拟主机路由可能 404
  headers.host = `${BACKEND_HOST}:${BACKEND_PORT}`

  const upstream = http.request(
    {
      host: BACKEND_HOST,
      port: BACKEND_PORT,
      method: req.method,
      path: req.url,
      headers
    },
    (up) => {
      res.writeHead(up.statusCode || 502, up.headers)
      // 关键：用 pipe 而不是先把 body 攒起来。
      // /api/chat/stream 是 SSE，攒起来就等于整段对话结束后才一次性吐出，
      // 用户会以为界面卡死。
      pipeline(up, res, (err) => {
        if (err && err.code !== 'ERR_STREAM_PREMATURE_CLOSE') {
          log('转发下游中断', req.url, err.message)
        }
      })
    }
  )

  upstream.on('error', (err) => {
    log('后端不可达', req.url, err.message)
    if (!res.headersSent) {
      res.writeHead(502, { 'Content-Type': 'application/json; charset=utf-8' })
    }
    res.end(
      JSON.stringify({
        code: 10002,
        message: `后端没有响应（${BACKEND_HOST}:${BACKEND_PORT}）：${err.message}`,
        data: null
      })
    )
  })

  // 客户端提前断开时把上游也掐掉，否则每关一个页面就漏一个连接
  req.on('aborted', () => upstream.destroy())
  pipeline(req, upstream, (err) => {
    if (err && err.code !== 'ERR_STREAM_PREMATURE_CLOSE') {
      log('请求体转发中断', req.url, err.message)
    }
  })
}

function sendFile(res, filePath) {
  const ext = path.extname(filePath).toLowerCase()
  const type = MIME[ext] || 'application/octet-stream'
  fs.stat(filePath, (err, st) => {
    if (err || !st.isFile()) {
      res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' })
      res.end('静态文件读取失败：' + filePath)
      return
    }
    // 带 hash 的资源可以长缓存；index.html 绝不能缓存，否则改了前端用户看不到
    const immutable = /\/assets\//.test(filePath.replace(/\\/g, '/'))
    res.writeHead(200, {
      'Content-Type': type,
      'Content-Length': st.size,
      'Cache-Control': immutable ? 'public, max-age=31536000, immutable' : 'no-cache'
    })
    pipeline(fs.createReadStream(filePath), res, () => {})
  })
}

function serveStatic(req, res) {
  // 去掉查询串，并防目录穿越：normalize 之后必须仍在 DIST 之内
  const rawPath = decodeURIComponent((req.url || '/').split('?')[0])
  const rel = path.normalize(rawPath).replace(/^([/\\])+/, '')
  const target = path.join(DIST, rel)

  if (rel && !fs.existsSync(target)) {
    // SPA 路由：/tasks/TASK-10001 这种路径磁盘上没有文件，交给前端路由
    sendFile(res, path.join(DIST, 'index.html'))
    return
  }
  if (!rel) {
    sendFile(res, path.join(DIST, 'index.html'))
    return
  }

  fs.stat(target, (err, st) => {
    if (!err && st.isFile()) {
      sendFile(res, target)
    } else {
      sendFile(res, path.join(DIST, 'index.html'))
    }
  })
}

const server = http.createServer((req, res) => {
  try {
    if (isApiPath(req.url || '/')) {
      proxy(req, res)
    } else {
      serveStatic(req, res)
    }
  } catch (e) {
    log('未捕获异常', req.url, e.message)
    if (!res.headersSent) {
      res.writeHead(500, { 'Content-Type': 'text/plain; charset=utf-8' })
    }
    res.end('网关内部错误：' + e.message)
  }
})

// SSE 长连接不能被 Node 默认的 5 秒空闲超时掐断
server.keepAliveTimeout = 0
server.headersTimeout = 0
server.requestTimeout = 0

server.on('error', (err) => {
  log('监听失败', BIND + ':' + PORT, err.message)
  process.exit(1)
})

server.listen(PORT, BIND, () => {
  let distOk = '缺'
  try {
    distOk = fs.existsSync(path.join(DIST, 'index.html')) ? '有' : '缺 index.html'
  } catch {
    distOk = '路径不可读'
  }
  log(`网关已就绪 http://${BIND}:${PORT}`)
  log(`静态目录 ${DIST}（${distOk}）`)
  log(`后端转发 ${BACKEND_HOST}:${BACKEND_PORT}`)
})

for (const sig of ['SIGINT', 'SIGTERM']) {
  process.on(sig, () => {
    log('收到 ' + sig + '，关闭')
    server.close(() => process.exit(0))
    setTimeout(() => process.exit(0), 3000)
  })
}
