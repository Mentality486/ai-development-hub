import http from './index'

/** 项目注册信息，字段与后端 HubProject 一一对应。 */
export interface ProjectView {
  id: number
  projectNo: string
  name: string
  description: string | null
  projectType: string
  localPath: string
  gitUrl: string | null
  defaultBranch: string
  techStack: string | null
  jdkVersion: string | null
  nodeVersion: string | null
  mavenSettings: string | null
  buildCommand: string | null
  testCommand: string | null
  rulesFile: string | null
  status: string
  /**
   * 负责这个项目的系统用户；null = 公共项目，所有人可见。
   *
   * 可见范围由它决定：团队长看全部，普通成员看自己负责的 + 公共的。
   * 与小明提示词里的项目清单是同一套口径 —— 两处不一致的话，
   * 小明会推荐一个成员根本派不了活的项目。
   */
  ownerUserId?: number | null
  taskTotal: number
  taskSuccess: number
  createdAt: string
  updatedAt: string
}

export interface ProjectConfigView {
  id: number
  projectId: number
  configKey: string
  configValue: string | null
  valueType: string
  description: string | null
}

export interface ProjectDetail {
  project: ProjectView
  configs: ProjectConfigView[]
  /** 执行策略开关，键是 useWorktree / allowLocalCommit / allowPush / allowMergeMain / allowDeploy */
  policy: Record<string, boolean>
}

/** 目录探查结果：注册时不强制目录存在，但要知道它现在能不能干活。 */
export interface ProjectProbe {
  projectNo: string
  localPath: string
  exists: boolean
  gitRepo?: boolean
  hasPom?: boolean
  hasPackageJson?: boolean
  hasRulesFile?: boolean
  subModulesWithPom?: string[]
  message: string
}

export function listProjects() {
  return http.get<ProjectView[]>('/projects')
}

export function getProject(id: number) {
  return http.get<ProjectDetail>(`/projects/${id}`)
}

export function createProject(body: Partial<ProjectView>) {
  return http.post<ProjectView>('/projects', body)
}

export function updateProject(id: number, body: Partial<ProjectView>) {
  return http.put<ProjectView>(`/projects/${id}`, body)
}

export function deleteProject(id: number) {
  return http.delete<void>(`/projects/${id}`)
}

/**
 * 改项目负责人。传 null = 收回成公共项目（所有人可见）。
 *
 * 不走 updateProject：那边是 `Partial<ProjectView>`，传 null 和"没传"
 * 在 JSON 里可能都是 `undefined`，后端分不清"收回"和"别动"。
 */
export function setProjectOwner(id: number, ownerUserId: number | null) {
  return http.post<void>(`/projects/${id}/owner`, { ownerUserId })
}

export function probeProject(id: number) {
  return http.get<ProjectProbe>(`/projects/${id}/probe`)
}

export function listProjectTypes() {
  return http.get<string[]>('/projects/types')
}

export function saveProjectConfig(id: number, body: { key: string; value: string; type?: string; description?: string }) {
  return http.post<void>(`/projects/${id}/configs`, body)
}

export function deleteProjectConfig(id: number, key: string) {
  return http.delete<void>(`/projects/${id}/configs/${key}`)
}

// ------------------------------------------------------------------ 目录与克隆

export interface DirEntry {
  name: string
  path: string
  /** 这个目录里已经有 .git，可以直接注册，不用再克隆。 */
  git: boolean
}

export interface DirListing {
  path: string
  /** 上一级；已经在浏览根上是 null。 */
  parent: string | null
  /** 浏览根，前端拿来显示"只能在 xxx 之下"。 */
  root: string
  dirs: DirEntry[]
  message?: string
}

/** 列目录。path 传空字符串 = 从浏览根（用户主目录）开始。 */
export function browseDirs(path: string) {
  return http.get<DirListing>('/projects/fs', { params: { path } })
}

/** 启动克隆，立刻返回任务 id —— 真实仓库要几十秒，同步调用会撞上 15 秒超时。 */
export function startProjectClone(gitUrl: string, localPath: string, branch?: string) {
  return http.post<{ id: string }>('/projects/clone', { gitUrl, localPath, branch })
}

export interface CloneState {
  id: string
  gitUrl: string
  targetPath: string
  /** RUNNING / DONE / FAILED */
  status: string
  log: string[]
  error: string | null
  finished: boolean
  ok: boolean
}

export function getProjectClone(id: string) {
  return http.get<CloneState>(`/projects/clone/${id}`)
}
