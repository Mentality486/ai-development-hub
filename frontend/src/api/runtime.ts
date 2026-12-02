import http from './index'

/** 一条 worktree 记录。branch 可能为 null（分离 HEAD 状态）。 */
export interface WorktreeInfo {
  path: string
  branch: string | null
}

export interface WorktreeResult {
  path: string
  branch: string
  repoPath: string
}

export interface CreateWorktreeReq {
  projectPath: string
  taskNo: string
  baseBranch?: string | null
  createBranch?: boolean
}

/** 执行环境探测结果。每项都是"真跑一次命令"得到的，不是读配置。 */
export interface EnvironmentInfo {
  java: {
    defaultVersion: string
    installed: Array<{ name: string; path: string; executable: boolean; version?: string }>
  }
  maven: { version: string; settingsExists: boolean }
  node: { version: string; npmVersion: string }
  git: { version: string; userName: string; userEmail: string }
}

export function listWorktrees(projectPath: string) {
  return http.get<WorktreeInfo[]>('/runtime/worktrees', { params: { projectPath } })
}

export function createWorktree(req: CreateWorktreeReq) {
  return http.post<WorktreeResult>('/runtime/worktrees', req)
}

export function removeWorktree(projectPath: string, taskNo: string, force = false) {
  return http.delete<void>('/runtime/worktrees', { params: { projectPath, taskNo, force } })
}

export function probeEnvironment() {
  return http.get<EnvironmentInfo>('/runtime/environment')
}
