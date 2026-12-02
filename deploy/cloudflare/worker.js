/**
 * Cloudflare Worker：管理后台静态资源 + API 反向代理。
 *
 * <p><b>为什么需要这个 Worker</b>：前端是 Vue SPA，运行时用相对路径 `/api/...` 调后端。
 * 把前端放到 Cloudflare 之后，浏览器访问的是 Cloudflare 域名，`/api` 请求也会打到 Cloudflare，
 * 那里没有 Spring Boot。所以必须由 Worker 把 `/api/*`、`/v1/*` 原样转发回 WSL 里的 Hub
 * （经 cloudflared 隧道）。这样前后端保持同源，Session/Token 都不需要 CORS 放行。
 *
 * <p><b>为什么只代理这两个前缀</b>（见 wrangler.toml 的 run_worker_first）：
 * 其余请求全部交给 Cloudflare 的静态资源层直接返回，Worker 不参与，
 * 既省 CPU 又让 SPA 的 index.html 回退由平台处理。
 *
 * <p><b>限制</b>：后端仍然跑在 WSL 里。Cloudflare 只承担"托管前端 + 提供一个公网入口"，
 * 不执行任何 Java/Agent 代码——Worker 是 V8 isolate，没有 JVM，也无法拉子进程。
 */

const PROXIED_PREFIXES = ['/api/', '/v1/']

function jsonError(message, status) {
  return new Response(
    JSON.stringify({ code: 50001, message, data: null, timestamp: Date.now() }),
    { status, headers: { 'Content-Type': 'application/json; charset=utf-8' } }
  )
}

export default {
  async fetch(request, env) {
    const url = new URL(request.url)

    const isProxied = PROXIED_PREFIXES.some((p) => url.pathname.startsWith(p))
    if (!isProxied) {
      // 正常情况下走不到这里（run_worker_first 只对 /api、/v1 生效），
      // 但直接 wrangler dev 或路由规则调整后可能进来，兜底交给静态资源。
      return env.ASSETS.fetch(request)
    }

    const origin = (env.HUB_ORIGIN || '').trim().replace(/\/+$/, '')
    if (!origin) {
      return jsonError(
        'HUB_ORIGIN 未配置：Worker 不知道该把请求转发到哪台 Hub。' +
          '请在部署时用 --var HUB_ORIGIN:<隧道地址> 指定，或运行 deploy/cloudflare/deploy.sh。',
        500
      )
    }

    const target = origin + url.pathname + url.search

    // 逐项拷贝请求头，而不是整包转发：
    // Host 必须由 fetch 按目标地址重写，否则隧道那头认不出虚拟主机；
    // cf-connecting-ip 之类是 Cloudflare 自己加的，透传会干扰后端取真实来源。
    const headers = new Headers(request.headers)
    headers.delete('host')
    headers.delete('cf-connecting-ip')
    headers.delete('cf-ipcountry')
    headers.delete('cf-ray')
    headers.set('X-Forwarded-Host', url.host)
    headers.set('X-Forwarded-Proto', url.protocol.replace(':', ''))

    const init = { method: request.method, headers, redirect: 'manual' }
    if (request.method !== 'GET' && request.method !== 'HEAD') {
      init.body = request.body
    }

    let upstream
    try {
      upstream = await fetch(target, init)
    } catch (e) {
      // 隧道断了是最常见的故障，这个错误必须说人话，否则前端只看到 502。
      return jsonError(
        '转发到 Hub 失败：' + (e && e.message ? e.message : String(e)) +
          '。通常是 WSL 里的 cloudflared 隧道已断开，或 Hub 没启动。',
        502
      )
    }

    const outHeaders = new Headers(upstream.headers)
    // hop-by-hop 头不能出现在下游响应里
    for (const h of ['connection', 'keep-alive', 'transfer-encoding', 'upgrade', 'content-encoding', 'content-length']) {
      outHeaders.delete(h)
    }

    // 直接透传 body 流，SSE（任务执行日志推送）才能逐条到达浏览器。
    // 注意：Cloudflare 对长连接有平台级空闲超时，前端 AgentConsole 已有 4 秒轮询兜底。
    return new Response(upstream.body, {
      status: upstream.status,
      statusText: upstream.statusText,
      headers: outHeaders
    })
  }
}
