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
