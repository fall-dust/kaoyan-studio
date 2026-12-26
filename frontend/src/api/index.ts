import { apiGet, apiPost, apiPut, apiDelete } from './client'
import type { Bank, BankGroup, QuestionItem, PaperItem, ViewItem, MenuNode, Subsystem, TagCategory, TagItem } from '@/types'

// 认证
export const authApi = {
  login: (username: string, password: string) => apiPost('/api/auth/login', { username, password }),
  logout: () => apiPost('/api/auth/logout'),
  me: () => apiGet('/api/auth/me'),
  changePassword: (oldPassword: string, newPassword: string) => apiPost('/api/auth/password', { oldPassword, newPassword }),
}

// 题库与分组
export const bankApi = {
  list: () => apiGet<{ banks: Bank[]; groups: BankGroup[] }>('/api/banks'),
  create: (data: any) => apiPost<Bank>('/api/banks', data),
  update: (id: number, data: any) => apiPut<Bank>(`/api/banks/${id}`, data),
  questions: (id: number, params?: any) => apiGet<QuestionItem[]>(`/api/banks/${id}/questions`, params),
  addMembers: (id: number, questionIds: number[]) => apiPost(`/api/banks/${id}/members`, { questionIds }),
  reorderMembers: (id: number, questionIds: number[], viewId?: number | null) => apiPost(`/api/banks/${id}/reorder`, { questionIds, viewId }),
  groups: () => apiGet<BankGroup[]>('/api/bank-groups'),
  createGroup: (data: any) => apiPost<BankGroup>('/api/bank-groups', data),
  updateGroup: (id: number, data: any) => apiPut<BankGroup>(`/api/bank-groups/${id}`, data),
}

// 题目与标签
export const questionApi = {
  search: (params?: any) => apiGet<QuestionItem[]>('/api/questions', params),
  detail: (id: number) => apiGet<QuestionItem>(`/api/questions/${id}/detail`),
  create: (data: any) => apiPost('/api/questions', data),
  update: (id: number, data: any) => apiPut(`/api/questions/${id}`, data),
  meta: (id: number, data: any) => apiPost(`/api/questions/${id}/meta`, data),
  pool: (id: number, action: 'in' | 'out' | 'restore') => apiPost(`/api/questions/${id}/pool`, { action }),
  tags: (id: number, tagIds: number[]) => apiPut(`/api/questions/${id}/tags`, { tagIds }),
  tagList: () => apiGet<{ categories: TagCategory[]; tags: TagItem[] }>('/api/tags'),
  createCategory: (data: any) => apiPost('/api/tag-categories', data),
  updateCategory: (id: number, data: any) => apiPost('/api/tag-categories', { ...data, id }),
  deleteCategory: (id: number) => apiDelete(`/api/tag-categories/${id}`),
  createTag: (data: any) => apiPost('/api/tags', data),
  updateTag: (id: number, data: any) => apiPost('/api/tags', { ...data, id }),
  deleteTag: (id: number) => apiDelete(`/api/tags/${id}`),
}

// 危险操作与回撤
export const undoApi = {
  preview: (actionType: string, payload: any) => apiPost<{ batchCode: string; summary: string; warning?: string; impact?: any; expiresAt?: string }>('/api/undo/preview', { actionType, payload }),
  execute: (batchCode: string) => apiPost('/api/undo/execute', { batchCode }),
  executeDirect: (actionType: string, payload: any) => apiPost('/api/undo/execute-direct', { actionType, payload }),
  undo: (batchCode: string) => apiPost(`/api/undo/${batchCode}`),
  active: () => apiGet<any[]>('/api/undo/active', undefined, { silent: true }),
  dismiss: (batchCode: string) => apiPost(`/api/undo/dismiss/${batchCode}`),
}

// 试卷与视图
export const paperApi = {
  list: () => apiGet<PaperItem[]>('/api/papers'),
  create: (data: any) => apiPost<PaperItem>('/api/papers', data),
  update: (id: number, data: any) => apiPut<PaperItem>(`/api/papers/${id}`, data),
  deletePaper: (id: number) => apiDelete<any>(`/api/papers/${id}`),
}

export const viewApi = {
  list: (subsystemId?: number) => apiGet<ViewItem[]>('/api/views', subsystemId ? { subsystemId } : undefined),
  create: (data: any) => apiPost<ViewItem>('/api/views', data),
  update: (id: number, data: any) => apiPut<ViewItem>(`/api/views/${id}`, data),
  mounts: (id: number) => apiGet<any>(`/api/views/${id}/mounts`),
  mount: (id: number, data: { bankIds?: number[]; questionIds?: number[] }) => apiPost(`/api/views/${id}/mounts`, data),
  questions: (id: number) => apiGet<QuestionItem[]>(`/api/views/${id}/questions`),
  byKeyQuestions: (viewKey: string) => apiGet<QuestionItem[]>(`/api/views/by-key/${encodeURIComponent(viewKey)}/questions`),
}

// 研习判卷与复现
export const studyApi = {
  grade: (data: any) => apiPost('/api/study/grade', data),
  manualScore: (data: any) => apiPost('/api/study/manual-score', data),
  drillSubmit: (data: any) => apiPost('/api/drill/submit', data),
  drillSkip: (data: any) => apiPost('/api/drill/skip', data),
  resetState: (questionId: number, viewKey?: string | null) => apiPost('/api/drill/reset-state', { questionId, viewKey }),
  resetView: (viewId: number, scope = 'all') => apiPost('/api/drill/reset-view', { viewId, scope }),
  progress: (viewId: number) => apiGet<any[]>(`/api/drill/progress/${viewId}`),
  saveProgress: (data: any) => apiPost('/api/drill/progress', data),
  attempts: (questionId: number) => apiGet<any[]>('/api/drill/attempts', { questionId }),
  logTime: (questionId: number, seconds: number) => apiPost('/api/study/time', { questionId, seconds }),
  reports: () => apiGet<any[]>('/api/reports'),
  archive: (params: { viewKey?: string; viewId?: number }) => apiGet<any>('/api/study/archive', params),
  directory: (params: { viewKey?: string; viewId?: number }) => apiGet<any>('/api/study/directory', params),
  inode: (questionId: number) => apiGet<any>('/api/study/inode/' + questionId),
  judgeLog: (params?: any) => apiGet<any>('/api/study/judge-log', params),
  kpIndex: (book: string) => apiGet<any>('/api/study/kp-index', { book }),
  center: (scope = 'all') => apiGet<any>('/api/study/center', { scope }),
  generateReport: (data: any) => apiPost<{ url: string }>('/api/reports/generate', data),
}

// AI
export const aiApi = {
  providers: () => apiGet<any[]>('/api/ai/providers'),
  createProvider: (data: any) => apiPost('/api/ai/providers', data),
  updateProvider: (id: number, data: any) => apiPut(`/api/ai/providers/${id}`, data),
  deleteProvider: (id: number) => apiDelete(`/api/ai/providers/${id}`),
  activateProvider: (id: number) => apiPost(`/api/ai/providers/${id}/activate`),
  toggleProvider: (id: number, enabled?: boolean) => apiPost(`/api/ai/providers/${id}/toggle`, enabled !== undefined ? { enabled } : {}),
  testProvider: (data: any) => apiPost('/api/ai/providers/test', data),
  prompts: () => apiGet<any[]>('/api/ai/prompts'),
  savePrompt: (data: any) => apiPost('/api/ai/prompts', data),
  activatePromptVersion: (id: number) => apiPost(`/api/ai/prompts/version/${id}/activate`),
  versions: (questionId: number) => apiGet<any[]>(`/api/ai/versions/${questionId}`),
  versionDetail: (versionId: number) => apiGet<any>(`/api/ai/version/detail/${versionId}`),
  activateVersion: (questionId: number, versionId: number) => apiPost(`/api/ai/version/${questionId}/activate/${versionId}`),
  applyVersion: (questionId: number, versionId: number, data?: { indices?: number[]; syncAnalysis?: boolean; setActive?: boolean }) =>
    apiPost<any>(`/api/ai/version/${questionId}/apply/${versionId}`, data || {}),
  deleteVersion: (versionId: number) => apiDelete<any>(`/api/ai/version/detail/${versionId}`),
  saveVersion: (questionId: number, data: any) => apiPost(`/api/ai/version/${questionId}`, data),
  tasks: () => apiGet<any[]>('/api/ai/tasks'),
  createTask: (data: any) => apiPost('/api/ai/tasks', data),
  taskDetail: (id: number | string) => apiGet<any>(`/api/ai/tasks/${id}`),
  retryStep: (id: number | string, stepKey: string) => apiPost(`/api/ai/tasks/${id}/retry-step`, { stepKey }),
  cancelTask: (id: number | string) => apiPost(`/api/ai/tasks/${id}/cancel`, {}),
  deleteTask: (id: number | string) => apiDelete(`/api/ai/tasks/${id}`),
  sessions: () => apiGet<any[]>('/api/ai/chat/sessions'),
  createSession: (title?: string, contextViewKey?: string) => apiPost<any>('/api/ai/chat/sessions', { title, contextViewKey }),
  updateSession: (id: number, data: { title?: string; contextViewKey?: string | null }) => apiPut(`/api/ai/chat/sessions/${id}`, data),
  renameSession: (id: number, title: string) => apiPut(`/api/ai/chat/sessions/${id}`, { title }),
  deleteSession: (id: number) => apiDelete(`/api/ai/chat/sessions/${id}`),
  stopChat: (id: number) => apiPost(`/api/ai/chat/sessions/${id}/stop`, {}),
  messages: (id: number) => apiGet<any[]>(`/api/ai/chat/sessions/${id}/messages`),
  sendMessage: (id: number, content: string) => apiPost<any>(`/api/ai/chat/sessions/${id}/messages`, { content }),
}

// 子系统与菜单
export const sysApi = {
  subsystems: (all = false) => apiGet<Subsystem[]>(all ? '/api/subsystems/all' : '/api/subsystems'),
  createSubsystem: (data: any) => apiPost('/api/subsystems', data),
  updateSubsystem: (id: number, data: any) => apiPut(`/api/subsystems/${id}`, data),
  deleteSubsystem: (id: number) => apiDelete(`/api/subsystems/${id}`),
  reorderSubsystem: (ids: number[]) => apiPost('/api/subsystems/reorder', { ids }),
  menus: () => apiGet<MenuNode[]>('/api/menus'),
  menusFlat: () => apiGet<MenuNode[]>('/api/menus/flat'),
  createMenu: (data: any) => apiPost('/api/menus', data),
  updateMenu: (id: number, data: any) => apiPut('/api/menus', { ...data, id }),
  deleteMenu: (id: number) => apiDelete(`/api/menus/${id}`),
  reorderMenu: (data: any) => apiPost('/api/menus/reorder', data),
}

// 运维与内容（题卡模块、数据模块、知识库、每日一句、文件、统计、RBAC、审计）
export const opsApi = {
  cardModules: () => apiGet<any[]>('/api/card-modules'),
  saveCardModule: (data: any) => apiPost('/api/card-modules', data),
  updateCardModule: (id: number, data: any) => apiPost('/api/card-modules', { ...data, id }),
  deleteCardModule: (id: number) => apiDelete(`/api/card-modules/${id}`),
  dataModules: () => apiGet<any[]>('/api/data-modules'),
  createDataModule: (data: any) => apiPost('/api/data-modules', data),
  updateDataModule: (id: number, data: any) => apiPost('/api/data-modules', { ...data, id }),
  deleteDataModule: (id: number) => apiDelete<any>(`/api/data-modules/${id}`),
  deletedDataModules: () => apiGet<any[]>('/api/data-modules/deleted/list'),
  restoreDataModule: (id: number) => apiPost(`/api/data-modules/${id}/restore`, {}),
  dataFields: (moduleId: number) => apiGet<any[]>('/api/data-modules').then((list: any) => (list.find((m: any) => m.id === moduleId)?.fields || [])),
  saveDataField: (moduleId: number, data: any) => apiPost(`/api/data-modules/${moduleId}/fields`, data),
  deleteDataField: (fieldId: number) => apiDelete(`/api/data-fields/${fieldId}`),
  dataRecords: (moduleId: number) => apiGet<any[]>(`/api/data-modules/${moduleId}/records`),
  saveDataRecord: (moduleId: number, data: any) => apiPost(`/api/data-modules/${moduleId}/records`, data),
  updateDataRecord: (moduleId: number, id: number, body: any) => apiPost(`/api/data-modules/${moduleId}/records`, { id, body }),
  deleteDataRecord: (id: number) => apiDelete(`/api/data-records/${id}`),
  kb: () => apiGet<any[]>('/api/kb'),
  saveKb: (data: any) => apiPost('/api/kb', data),
  updateKb: (id: number, data: any) => apiPost('/api/kb', { ...data, id }),
  deleteKb: (id: number) => apiDelete(`/api/kb/${id}`),
  daily: () => apiGet<any>('/api/daily'),
  dailyToday: () => apiGet<any>('/api/daily/today'),
  saveDailyCategory: (data: any) => apiPost('/api/daily/category', data),
  saveDailyLine: (data: any) => apiPost('/api/daily/line', data),
  updateDailyLine: (id: number, data: any) => apiPost('/api/daily/line', { ...data, id }),
  deleteDailyLine: (id: number) => apiDelete<any>(`/api/daily/line/${id}`),
  dailyParse: (text: string, categoryId?: number) => apiPost<any>('/api/daily/parse', { text, categoryId }),
  dailyGen: (data: { categoryId?: number; theme?: string; count?: number; save?: boolean }) => apiPost<any>('/api/daily/gen', data),
  dailyVerify: (text: string, source?: string, characterName?: string) => apiPost<any>('/api/daily/verify', { text, source, characterName }),
  upload: (file: File, subDir?: string) => {
    const fd = new FormData()
    fd.append('file', file)
    if (subDir) fd.append('subDir', subDir)
    return apiPost<{ url: string; name: string; size: number }>('/api/files/upload', fd)
  },
  files: () => apiGet<any[]>('/api/files'),
  deleteFile: (id: number) => apiDelete(`/api/files/${id}`),
  stats: () => apiGet<any>('/api/stats/overview'),
  statsDashboard: (scope = 'all') => apiGet<any>('/api/stats/dashboard', { scope }),
  rescueLegacy: () => apiPost<any>('/api/ops/rescue-legacy', { confirm: true }),
  users: () => apiGet<any[]>('/api/users'),
  createUser: (data: any) => apiPost('/api/users', data),
  updateUser: (uid: string, data: any) => apiPut(`/api/users/${uid}`, data),
  resetUserPassword: (uid: string, password: string) => apiPost(`/api/users/${uid}/reset-password`, { password }),
  unlockUser: (uid: string) => apiPost(`/api/users/${uid}/unlock`),
  kickUser: (uid: string) => apiPost(`/api/users/${uid}/kick`, {}),
  rbac: () => apiGet<any>('/api/rbac'),
  createRole: (data: any) => apiPost('/api/rbac/roles', data),
  updateRole: (id: number, data: any) => apiPut(`/api/rbac/roles/${id}`, data),
  deleteRole: (id: number) => apiDelete(`/api/rbac/roles/${id}`),
  audit: (params?: any) => apiGet<any>('/api/audit', params),
  opsLogs: (type: 'out' | 'err' = 'out', lines = 200) => apiGet<any>('/api/ops/logs', { type, lines }),
  userKvGet: (key: string) => apiGet<any>(`/api/user-kv/${encodeURIComponent(key)}`),
  userKvPut: (key: string, value: any) => apiPut(`/api/user-kv/${encodeURIComponent(key)}`, { value }),
  profile: () => apiGet<any>('/api/profile'),
  saveProfile: (data: any) => apiPut('/api/profile', data),
}


