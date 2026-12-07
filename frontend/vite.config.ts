import { defineConfig, type Plugin } from 'vite'
import vue from '@vitejs/plugin-vue'
import path from 'node:path'

/**
 * 截图用的登录播种页，只在 dev server 里存在。
 *
 * 之前它放在 public/__seed.html：public 下的东西会被原样拷进 dist/，
 * 于是"自动提交账号密码并把令牌写进 localStorage"的脚本跟着打进了生产包。
 * 那是验证工具，不该出现在交付物里。改成中间件后，`vite build` 产出的
 * dist 里不存在这个路径，而本地截图流程仍然走同一套命令。
 *
 * 只在 serve 阶段注册（apply: 'serve'），build 时不生效。
 */
function seedPage(): Plugin {
  return {
    name: 'aihub-seed-page',
    apply: 'serve',
    configureServer(server) {
      server.middlewares.use('/__seed.html', (_req, res) => {
        res.setHeader('Content-Type', 'text/html; charset=utf-8')
        res.end(`<!DOCTYPE html>
<html lang="zh-CN"><head><meta charset="UTF-8" /><title>seed</title></head>
<body><script>
(async function () {
  const q = new URLSearchParams(location.search)
  const next = q.get('next') || '/dashboard'
  const u = q.get('u') || 'admin'
  const p = q.get('p') || 'admin123'
  try {
    const res = await fetch('/api/auth/login', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ username: u, password: p })
    })
    const body = await res.json()
    if (body && body.code === 0 && body.data && body.data.token) {
      const u2 = body.data.user || {}
      localStorage.setItem('aihub_token', body.data.token)
      localStorage.setItem('aihub_user', u2.displayName || u2.username || 'admin')
      localStorage.setItem('aihub_uid', String(u2.id || ''))
    } else {
      document.title = 'seed failed: ' + JSON.stringify(body)
    }
  } catch (e) {
    document.title = 'seed error: ' + e
  }
  location.replace(next)
})()
</script></body></html>`)
      })
    }
  }
}

export default defineConfig({
  plugins: [vue(), seedPage()],
  resolve: { alias: { '@': path.resolve(__dirname, 'src') } },
  server: {
    host: '127.0.0.1',
    port: 15173,
    proxy: {
      '/api': { target: 'http://127.0.0.1:18080', changeOrigin: true },
      '/v1': { target: 'http://127.0.0.1:18080', changeOrigin: true }
    }
  },
  /**
   * preview 是跑构建产物那条路，**它不会继承 server.proxy**。
   *
   * 这一点很容易漏：改成 preview 托管之后，页面能打开、静态资源正常、
   * 登录按钮点下去却一直转圈 —— 因为 /api/auth/login 打到了 15173 自己身上，
   * 而那里只有静态文件处理中间件。开发时用 server.proxy 一切正常，
   * 所以这个坑只在"按生产方式跑"的时候才现形。
   *
   * 两份配置必须同时存在且内容一致，改一处要改两处。
   */
  preview: {
    host: '127.0.0.1',
    port: 15173,
    proxy: {
      '/api': { target: 'http://127.0.0.1:18080', changeOrigin: true },
      '/v1': { target: 'http://127.0.0.1:18080', changeOrigin: true }
    }
  }
})
