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

export interface SettingBundle {
  items: SettingItem[]
  weights: Weights
  dispatch: DispatchConf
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
