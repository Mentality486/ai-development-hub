import http from './index'

/** 设置项。键名与 hub_setting.setting_key 一致。 */
export interface SettingItem {
  id: number
  settingKey: string
  settingVal: string
  valType: 'INT' | 'DECIMAL' | 'BOOLEAN' | 'STRING'
  groupName: string
  label: string
  hint: string
  minVal: number | null
  maxVal: number | null
  builtin: number
  updatedBy: string
  updatedAt: string
}

export interface Weights {
  capability: number
  success: number
  load: number
  preference: number
  cost: number
  total: number
  balanced: boolean
}

export interface DispatchConf {
  retryMax: number
  timeoutMinutes: number
  queueMax: number
}

/**
 * 当前实际生效的值。
 *
 * <p>注意它和 items 里的 settingVal 不是一回事：表里存 0 而代码按 180 兜底时，
 * 两边就对不上。页面显示"生效值"用这一组，编辑框回填用 items。
 */
export interface EffectiveConf {
  auditRetentionDays: number
  approvalExpireMinutes: number
  agentRunTimeoutMinutes: number
  memoryPerScope: number
  memoryItemChars: number
  memoryTotalChars: number
}

export interface SettingBundle {
  items: SettingItem[]
  weights: Weights
  dispatch: DispatchConf
  effective: EffectiveConf
}

export function listSettings(group?: string) {
  return http.get<SettingBundle>('/settings', { params: { group } })
}

export function updateSetting(key: string, value: string, oldValue?: string) {
  return http.put<SettingItem>(`/settings/${encodeURIComponent(key)}`, { value, oldValue })
}

/** 五项权重一次性提交。逐项提交会卡在合计不为 100 的中间态，见后端注释。 */
export function updateWeights(values: Record<string, string>) {
  return http.put<{ changed: Record<string, SettingItem>; weights: Weights }>('/settings/weights', {
    values,
  })
}
