/* 原型外壳：侧边栏 + 顶栏。每个页面调用 renderShell(activeKey, crumbs) */

const ICONS = {
  home: '<path d="M3 10.5 12 3l9 7.5V21a1 1 0 0 1-1 1h-5v-7H9v7H4a1 1 0 0 1-1-1z"/>',
  bot: '<rect x="4" y="8" width="16" height="12" rx="3"/><path d="M12 8V4M9 4h6"/><circle cx="9" cy="14" r="1.3"/><circle cx="15" cy="14" r="1.3"/>',
  pulse: '<path d="M2 12h4l3 8 6-16 3 8h4"/>',
  sliders: '<path d="M4 6h10M18 6h2M4 12h4M12 12h8M4 18h12M19 18h1"/><circle cx="16" cy="6" r="2"/><circle cx="10" cy="12" r="2"/><circle cx="17" cy="18" r="2"/>',
  task: '<rect x="4" y="4" width="16" height="17" rx="2"/><path d="M8 3v4M16 3v4M8 11h8M8 15h5"/>',
  detail: '<path d="M14 3H6a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V9z"/><path d="M14 3v6h6M9 14h6M9 17h4"/>',
  folder: '<path d="M3 7a2 2 0 0 1 2-2h4l2 2.5h8a2 2 0 0 1 2 2V18a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"/>',
  gear2: '<circle cx="12" cy="12" r="3"/><path d="M19.4 15a1.6 1.6 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.6 1.6 0 0 0-2.7 1.1V21a2 2 0 1 1-4 0v-.1A1.6 1.6 0 0 0 7.5 19l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.6 1.6 0 0 0-1.1-2.7H3a2 2 0 1 1 0-4h.1A1.6 1.6 0 0 0 4.7 7.5l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.6 1.6 0 0 0 1.8.3H9a1.6 1.6 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.6 1.6 0 0 0 2.7 1.1l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.6 1.6 0 0 0-.3 1.8V9a1.6 1.6 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.6 1.6 0 0 0-1.5 1z"/>',
  id: '<rect x="3" y="5" width="18" height="14" rx="2"/><circle cx="9" cy="11" r="2"/><path d="M6 16c0-1.5 1.3-2.5 3-2.5s3 1 3 2.5M14 10h4M14 14h3"/>',
  brain: '<path d="M9 3a3 3 0 0 0-3 3 3 3 0 0 0-1 5.8V15a3 3 0 0 0 3 3h1V3z"/><path d="M15 3a3 3 0 0 1 3 3 3 3 0 0 1 1 5.8V15a3 3 0 0 1-3 3h-1V3z"/>',
  route: '<circle cx="6" cy="6" r="2.5"/><circle cx="18" cy="18" r="2.5"/><path d="M8.5 6H14a3 3 0 0 1 0 6H9a3 3 0 0 0 0 6h6.5"/>',
  check: '<path d="M9 3H6a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V5a2 2 0 0 0-2-2h-3"/><rect x="9" y="2" width="6" height="4" rx="1"/><path d="M8.5 13l2.5 2.5L16 11"/>',
  log: '<path d="M4 4h9l7 7v9a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1z"/><path d="M13 4v5h5M8 13h8M8 17h5"/>',
  wechat: '<path d="M8.5 4C5 4 2 6.6 2 9.8c0 1.8 1 3.4 2.6 4.5L4 17l2.9-1.4c.5.1 1 .2 1.6.2h.5"/><path d="M15.5 9C19 9 22 11.6 22 14.8c0 1.4-.6 2.7-1.7 3.7L21 21l-2.6-1.2c-.5.1-1 .2-1.6.2-3.5 0-6.3-2.4-6.3-5.2S12 9 15.5 9z"/>',
  sys: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M3 9h18M8 4V2M16 4V2"/><circle cx="7.5" cy="13" r="1"/><circle cx="12" cy="13" r="1"/><circle cx="16.5" cy="13" r="1"/>',
  bell: '<path d="M18 9a6 6 0 1 0-12 0c0 5-2 6-2 6h16s-2-1-2-6"/><path d="M10.5 20a2 2 0 0 0 3 0"/>',
  search: '<circle cx="11" cy="11" r="6.5"/><path d="M16 16l4.5 4.5"/>',
  refresh: '<path d="M20 11a8 8 0 1 0-1.6 5.6"/><path d="M20 5v6h-6"/>',
  plus: '<path d="M12 5v14M5 12h14"/>',
  filter: '<path d="M3 5h18l-7 8v6l-4 2v-8z"/>',
  play: '<path d="M7 4l12 8-12 8z"/>',
  pause: '<rect x="7" y="4" width="4" height="16"/><rect x="14" y="4" width="4" height="16"/>',
  x: '<path d="M6 6l12 12M18 6L6 18"/>',
  terminal: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M7 9l3 3-3 3M13 15h4"/>',
  git: '<circle cx="6" cy="6" r="2.5"/><circle cx="6" cy="18" r="2.5"/><circle cx="18" cy="9" r="2.5"/><path d="M6 8.5v7M18 11.5c0 3-3 3.5-6 4"/>',
  shield: '<path d="M12 3l8 3v6c0 5-3.5 8-8 9-4.5-1-8-4-8-9V6z"/><path d="M9 12l2 2 4-4"/>',
  db: '<ellipse cx="12" cy="6" rx="8" ry="3"/><path d="M4 6v12c0 1.7 3.6 3 8 3s8-1.3 8-3V6"/><path d="M4 12c0 1.7 3.6 3 8 3s8-1.3 8-3"/>',
  user: '<circle cx="12" cy="8" r="4"/><path d="M4 21c0-4 3.6-6 8-6s8 2 8 6"/>',
};

function icon(name, cls = '') {
  return `<svg class="${cls}" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.7"
    stroke-linecap="round" stroke-linejoin="round">${ICONS[name] || ''}</svg>`;
}

const MENU = [
  { group: '概览', items: [
    { k: 'dashboard', n: '系统首页', i: 'home', href: '01-dashboard.html' },
  ]},
  { group: 'Agent', items: [
    { k: 'agents', n: 'Agent 管理', i: 'bot', href: '02-agents.html' },
    { k: 'agent-status', n: '运行状态', i: 'pulse', href: '03-agent-status.html' },
    { k: 'agent-cap', n: '能力配置', i: 'sliders', href: '04-agent-capability.html' },
  ]},
  { group: '任务', items: [
    { k: 'tasks', n: '任务管理', i: 'task', href: '05-tasks.html' },
    { k: 'task-detail', n: '任务详情', i: 'detail', href: '06-task-detail.html' },
  ]},
  { group: '项目', items: [
    { k: 'projects', n: '项目管理', i: 'folder', href: '07-projects.html' },
    { k: 'project-cfg', n: '项目配置', i: 'gear2', href: '08-project-config.html' },
  ]},
  { group: '中枢', items: [
    { k: 'identity', n: 'AI 身份', i: 'id', href: '09-identity.html' },
    { k: 'memory', n: '记忆管理', i: 'brain', href: '10-memory.html' },
    { k: 'dispatch', n: '调度规则', i: 'route', href: '11-dispatch.html' },
  ]},
  { group: '治理', items: [
    { k: 'approval', n: '审批中心', i: 'check', href: '12-approval.html', badge: '3' },
    { k: 'audit', n: '操作日志', i: 'log', href: '13-audit.html' },
  ]},
  { group: '系统', items: [
    { k: 'wechat', n: '微信连接', i: 'wechat', href: '14-wechat.html' },
    { k: 'settings', n: '系统配置', i: 'sys', href: '15-settings.html' },
  ]},
];

function renderShell(active, crumbs = []) {
  const menuHtml = MENU.map(g => `
    <div class="menu-group">${g.group}</div>
    ${g.items.map(it => `
      <a class="menu-item ${it.k === active ? 'active' : ''}" href="${it.href}">
        ${icon(it.i)}<span>${it.n}</span>
        ${it.badge ? `<span class="badge">${it.badge}</span>` : ''}
      </a>`).join('')}
  `).join('');

  const crumbHtml = ['AI 研发中枢', ...crumbs].map((c, i, a) =>
    i === a.length - 1 ? `<b>${c}</b>` : `<span>${c}</span>`
  ).join('<span class="sep">/</span>');

  return `
  <div class="app">
    <aside class="sidebar">
      <div class="logo">
        <div class="logo-mark">明</div>
        <div class="logo-tx"><b>AI 研发中枢</b><span>Development Hub</span></div>
      </div>
      <nav class="menu">${menuHtml}</nav>
      <div class="side-foot">
        <div><b>v0.1.0</b> · 阶段一已完成</div>
        <div style="margin-top:4px">localhost:18080</div>
      </div>
    </aside>
    <div class="main">
      <header class="topbar">
        <div class="crumb">${crumbHtml}</div>
        <div class="top-right">
          <div class="wechat-state"><span class="dot green"></span>微信已连接 · 小明在线</div>
          <div class="top-ico">${icon('search')}</div>
          <div class="top-ico" style="position:relative">${icon('bell')}
            <span style="position:absolute;top:7px;right:8px;width:6px;height:6px;background:#f56c6c;border-radius:50%"></span>
          </div>
          <div class="top-user">
            <div class="avatar a4">管</div><span>管理员</span>
          </div>
        </div>
      </header>
      <div class="content" id="page"></div>
    </div>
  </div>`;
}

function mount(active, crumbs, bodyHtml) {
  document.body.innerHTML = renderShell(active, crumbs);
  document.getElementById('page').innerHTML = bodyHtml;
}
