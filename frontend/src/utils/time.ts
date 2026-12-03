/**
 * 时间显示的统一口径。
 *
 * <p>为什么要有这个文件：后端把 LocalDateTime 序列化成 ISO-8601
 * （`2026-12-03T14:56:37.127`），而各处页面原先各自 `replace('T',' ').slice(...)`，
 * 于是同一个界面上出现了三种写法 —— 带毫秒的、截到 19 位的、截到 16 位的；
 * 还有几处（用户页「最近登录」、微信页「最近消息」）忘了处理，
 * 直接把 `T` 和时间之间的那一截暴露给用户看。
 *
 * <p>这里只做两件事：把 ISO 串整理成「年-月-日 时:分」，以及「多久以前」。
 * 不引入 dayjs / date-fns —— 需求只有这两种格式，为此多一个 200KB 的依赖不划算。
 */

/** 把后端的时间串整理成 `2026-12-03 14:56`。空值返回 `—`。 */
export function fmtTime(v?: string | null): string {
  if (!v) return '—'
  const s = String(v).replace('T', ' ')
  // 后端偶尔会带 Z 或时区偏移，这里不换算时区：库里的值本来就是本机时间，
  // 换算反而会凭空差几个小时。
  return s.slice(0, 16)
}

/** 把后端的时间串整理成 `2026-12-03 14:56:37`（要看秒的场景用）。 */
export function fmtTimeSec(v?: string | null): string {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 19)
}

/**
 * 相对时间：刚刚 / N 分钟前 / N 小时前 / N 天前，超过 30 天回退成绝对时间。
 *
 * <p>列表里「37 秒前」比「2026-12-03 14:56:37」更容易判断"这条是不是刚发生"，
 * 但太老的时间用相对说法（"3 个月前"）反而不好核对，所以有个切换点。
 */
export function fmtAgo(v?: string | null): string {
  if (!v) return '—'
  // 后端不带时区，`new Date('2026-12-03T14:56:37')` 在现代浏览器里按本地时间解析，
  // 这正是我们要的；但带 Z 或 +08:00 的值也能正确解析，不用特殊处理。
  const t = new Date(String(v).replace(' ', 'T')).getTime()
  if (Number.isNaN(t)) return fmtTime(v)
  const diff = Date.now() - t
  if (diff < 0) return fmtTime(v) // 时钟偏了，别显示"-3 分钟前"
  const min = Math.floor(diff / 60000)
  if (min < 1) return '刚刚'
  if (min < 60) return `${min} 分钟前`
  const hour = Math.floor(min / 60)
  if (hour < 24) return `${hour} 小时前`
  const day = Math.floor(hour / 24)
  if (day < 30) return `${day} 天前`
  return fmtTime(v)
}

/** 相对时间 + 绝对时间，鼠标悬停看全。用在表格里最省事。 */
export function agoTitle(v?: string | null): string {
  return v ? fmtTimeSec(v) : ''
}
