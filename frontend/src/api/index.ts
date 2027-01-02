import { apiGet, apiPost, apiPut, apiDelete } from './client'
import type { Bank, BankGroup, QuestionItem, ViewItem, MenuNode, Subsystem, TagCategory, TagItem, UserInfo } from '@/types'

// 认证
export const authApi = {
  login: (username: string, password: string) => apiPost('/api/auth/login', { username, password }, { silent: true }),
  register: (data: { username: string; displayName?: string; password: string; confirmPassword: string }) =>
    apiPost<UserInfo>('/api/auth/register', data, { silent: true }),
  usernameAvailability: (username: string, signal?: AbortSignal) =>
    apiGet<{ available: boolean; message: string; username: string }>('/api/auth/username-availability', { username }, { silent: true, signal }),
  logout: () => apiPost('/api/auth/logout'),
  me: () => apiGet('/api/auth/me'),
  changePassword: (oldPassword: string, newPassword: string) => apiPost('/api/auth/password', { oldPassword, newPassword }),
  /** 账号注销：查看冷静期进度 / 提交申请（需登录密码确认）/ 冷静期内撤销 */
  accountCancelStatus: () => apiGet<any>('/api/account/cancel'),
  requestAccountCancel: (password: string) => apiPost<any>('/api/account/cancel', { password }),
  revokeAccountCancel: () => apiPost<any>('/api/account/cancel/revoke', {}),
}

// 题库与分组
export const bankApi = {
  list: () => apiGet<{ banks: Bank[]; groups: BankGroup[]; unassignedCount?: number }>('/api/banks'),
  create: (data: any) => apiPost<Bank>('/api/banks', data),
  update: (id: number, data: any) => apiPut<Bank>(`/api/banks/${id}`, data),
  questions: (id: number, params?: any) => apiGet<QuestionItem[]>(`/api/banks/${id}/questions`, params),
  groups: () => apiGet<BankGroup[]>('/api/bank-groups'),
  createGroup: (data: any) => apiPost<BankGroup>('/api/bank-groups', data),
  updateGroup: (id: number, data: any) => apiPut<BankGroup>(`/api/bank-groups/${id}`, data),
  reorderStructure: (data: { groups?: Array<{ id: number; sortOrder: number }>; banks?: Array<{ id: number; groupId: number | null; sortOrder: number }> }) => apiPost('/api/banks/reorder-structure', data),
}

// 题目与标签
export const questionApi = {
  search: (params?: any) => apiGet<QuestionItem[]>('/api/questions', params),
  detail: (id: number) => apiGet<QuestionItem>(`/api/questions/${id}/detail`),
  create: (data: any) => apiPost('/api/questions', data),
  update: (id: number, data: any) => apiPut(`/api/questions/${id}`, data),
  pool: (id: number, action: 'in' | 'out' | 'restore') => apiPost(`/api/questions/${id}/pool`, { action }),
  tags: (id: number, tagIds: number[]) => apiPut(`/api/questions/${id}/tags`, { tagIds }),
  batchSubject: (questionIds: number[], subjectCode: string) =>
    apiPost<{ subjectCode: string; subjectName: string; updated: number; skipped: number }>('/api/questions/batch-subject', { questionIds, subjectCode }),
  tagList: () => apiGet<{ categories: TagCategory[]; tags: TagItem[] }>('/api/tags'),
  createCategory: (data: any) => apiPost('/api/tag-categories', data),
  updateCategory: (id: number, data: any) => apiPost('/api/tag-categories', { ...data, id }),
  createTag: (data: any) => apiPost('/api/tags', data),
  updateTag: (id: number, data: any) => apiPost('/api/tags', { ...data, id }),
}


// 共享题库：统一共享包（一次发布一个不可变包，引入即本地复制）
export const sharePackApi = {
  market: (params?: { keyword?: string; subjectName?: string; label?: string; hideImported?: boolean; sortBy?: string; page?: number; size?: number }) =>
    apiGet<{ total: number; page: number; size: number; list: any[] }>('/api/share-packs/market', params),
  marketFacets: () => apiGet<{ subjects: { name: string; packCount: number }[]; labels: { name: string; color: string; packCount: number }[] }>('/api/share-packs/market-facets'),
  mine: () => apiGet<any[]>('/api/share-packs/mine'),
  detail: (packUid: string) => apiGet<any>(`/api/share-packs/${encodeURIComponent(packUid)}`),
  publish: (data: any) => apiPost<any>('/api/share-packs', data),
  importPack: (packUid: string, data: any) => apiPost<any>(`/api/share-packs/${encodeURIComponent(packUid)}/import`, data),
  importPreview: (packUid: string, data: any) => apiPost<any>(`/api/share-packs/${encodeURIComponent(packUid)}/import-preview`, data),
  withdraw: (packUid: string) => apiPost<any>(`/api/share-packs/${encodeURIComponent(packUid)}/withdraw`, {}),
  updateBasicInfo: (packUid: string, data: { title: string; description?: string; labels?: { name: string; color: string }[] }) =>
    apiPut<any>(`/api/share-packs/${encodeURIComponent(packUid)}`, data),
  republish: (packUid: string) => apiPost<any>(`/api/share-packs/${encodeURIComponent(packUid)}/republish`, {}),
  archive: (packUid: string) => apiPost<any>(`/api/share-packs/${encodeURIComponent(packUid)}/archive`, {}),
  forkDraft: (packUid: string) => apiGet<any>(`/api/share-packs/${encodeURIComponent(packUid)}/fork-draft`),
  selectableQuestions: (params?: { bankId?: number | null; keyword?: string; subject?: string }) =>
    apiGet<any[]>('/api/share-packs/selectable-questions', params),
}

// 危险操作与回撤
export const undoApi = {
  preview: (actionType: string, payload: any) => apiPost<{ batchCode: string; summary: string; warning?: string; impact?: any; expiresAt?: string }>('/api/undo/preview', { actionType, payload }),
  execute: (batchCode: string) => apiPost('/api/undo/execute', { batchCode }),
  undo: (batchCode: string) => apiPost(`/api/undo/${batchCode}`),
  active: () => apiGet<any[]>('/api/undo/active', undefined, { silent: true }),
  dismiss: (batchCode: string) => apiPost(`/api/undo/dismiss/${batchCode}`),
}

// 视图与题单（视图自有有序快照题单，与题库解耦）
export const viewApi = {
  list: (subsystemId?: number) => apiGet<ViewItem[]>('/api/views', subsystemId ? { subsystemId } : undefined),
  create: (data: any) => apiPost<ViewItem>('/api/views', data),
  copy: (id: number, name?: string) => apiPost<ViewItem>(`/api/views/${id}/copy`, { name: name || undefined }),
  update: (id: number, data: any) => apiPut<ViewItem>(`/api/views/${id}`, data),
  groups: () => apiGet<any[]>('/api/view-groups'),
  createGroup: (data: any) => apiPost<any>('/api/view-groups', data),
  updateGroup: (id: number, data: any) => apiPut<any>(`/api/view-groups/${id}`, data),
  reorderStructure: (data: { groups?: Array<{ id: number; sortOrder: number }>; views?: Array<{ id: number; groupId: number | null; sortOrder: number }> }) => apiPost('/api/views/reorder-structure', data),
  items: (id: number) => apiGet<any[]>(`/api/views/${id}/items`),
  addItems: (id: number, questionIds: number[], sourceBankId?: number | null) => apiPost(`/api/views/${id}/items/add`, { questionIds, sourceBankId: sourceBankId || undefined }),
  importBanks: (id: number, bankIds: number[]) => apiPost(`/api/views/${id}/items/import-banks`, { bankIds }),
  removeItems: (id: number, questionIds: number[]) => apiPost(`/api/views/${id}/items/remove`, { questionIds }),
  updateItem: (id: number, questionId: number, data: { itemNo?: string | null; maxScoreOverride?: number | null }) => apiPut(`/api/views/${id}/items/${questionId}`, data),
  reorderItems: (id: number, questionIds: number[]) => apiPost(`/api/views/${id}/items/reorder`, { questionIds }),
  sourceBanks: (id: number) => apiGet<any[]>(`/api/views/${id}/source-banks`),
  syncCandidates: (id: number) => apiGet<{ totalNew: number; groups: any[] }>(`/api/views/${id}/sync-candidates`),
  mount: (id: number, data: { bankIds?: number[]; questionIds?: number[] }) => apiPost(`/api/views/${id}/mounts`, data),
}

// 作答批次（首刷批次封存后永久只读；研习批次相互隔离）
export const sessionApi = {
  listByView: (viewId: number) => apiGet<{ items: any[]; firstSession: any; activeSession: any; latestStudySession: any }>(`/api/views/${viewId}/study-sessions`),
  detail: (id: number) => apiGet<any>(`/api/study-sessions/${id}`),
  start: (data: { viewId: number; kind?: 'FIRST' | 'STUDY'; fresh?: boolean; title?: string }) => apiPost<any>('/api/study-sessions', data),
  saveAnswers: (id: number, answers: Array<{ questionId: number; userAnswer: string }>) => apiPut<any>(`/api/study-sessions/${id}/answers`, { answers }),
  /** 修订某批次某题的判卷诊断与讲评（note_md）；不改动得分、作答与封存状态 */
  updateNote: (id: number, questionId: number, noteMd: string) => apiPut<{ sessionId: number; questionId: number; noteMd: string }>(`/api/study-sessions/${id}/items/${questionId}/note`, { noteMd }),
  grade: (id: number, data: any) => apiPost<any>(`/api/study-sessions/${id}/grade`, data),
  seal: (id: number) => apiPost<any>(`/api/study-sessions/${id}/seal`, {}),
  exportPdf: (id: number) => apiPost<{ url: string }>(`/api/study-sessions/${id}/export-pdf`, {}),
  remove: (id: number) => apiDelete<void>(`/api/study-sessions/${id}`),
}

// 研习判卷与复现
export const studyApi = {
  manualScore: (data: any) => apiPost('/api/study/manual-score', data),
  resetState: (questionId: number, viewKey?: string | null) => apiPost('/api/drill/reset-state', { questionId, viewKey }),
  attempts: (questionId: number) => apiGet<any[]>('/api/drill/attempts', { questionId }),
  logTime: (questionId: number, seconds: number) => apiPost('/api/study/time', { questionId, seconds }),
  reports: () => apiGet<any[]>('/api/reports'),
  directory: (params: { viewKey?: string; viewId?: number; sessionId?: number; basis?: string }) => apiGet<any>('/api/study/directory', params),
  inode: (questionId: number) => apiGet<any>('/api/study/inode/' + questionId),
  judgeLog: (params?: any) => apiGet<any>('/api/study/judge-log', params),
  kpIndex: (book: string) => apiGet<any>('/api/study/kp-index', { book }),
  hub: (params?: { scope?: string; spaceId?: number | null }) => apiGet<any>('/api/study/hub', params || {}),
  generateReport: (data: any) => apiPost<{ url: string }>('/api/reports/generate', data),
}

function notifyBackgroundTaskRefresh() {
  try { window.dispatchEvent(new CustomEvent('studio-bg-tasks-refresh')) } catch { /* 非浏览器环境忽略 */ }
}

// 后台任务中心（每日一句生成、每日一句自动核对、单题精讲、批量精讲统一契约）
export const backgroundTaskApi = {
  active: () => apiGet<any[]>('/api/background-tasks', undefined, { silent: true }),
  recent: (limit = 20, status?: string, kind?: string) => {
    const params: Record<string, any> = { limit }
    if (status) params.status = status
    if (kind) params.kind = kind
    return apiGet<any[]>('/api/background-tasks/recent', params, { silent: true })
  },
  cancel: async (data: { kind: string; taskId: string }) => {
    const res = await apiPost<any>('/api/background-tasks/cancel', data)
    notifyBackgroundTaskRefresh()
    return res
  },
  retry: async (data: { kind: string; taskId: string }) => {
    const res = await apiPost<any>('/api/background-tasks/retry', data)
    notifyBackgroundTaskRefresh()
    return res
  },
  markSeen: async (data: { kind: string; taskId: string }) => {
    const res = await apiPost<void>('/api/background-tasks/mark-seen', data, { silent: true })
    notifyBackgroundTaskRefresh()
    return res
  },
  markAllSeen: async () => {
    const res = await apiPost<void>('/api/background-tasks/mark-all-seen', {}, { silent: true })
    notifyBackgroundTaskRefresh()
    return res
  },
  hide: async (data: { kind: string; taskId: string }) => {
    const res = await apiPost<void>('/api/background-tasks/hide', data, { silent: true })
    notifyBackgroundTaskRefresh()
    return res
  },
  clearRecent: async () => {
    const res = await apiPost<void>('/api/background-tasks/clear-recent', {}, { silent: true })
    notifyBackgroundTaskRefresh()
    return res
  },
}

// 全新 AI 精讲（从零设计：按题定制块序列 + DAG 过程可观测 + 版本回滚）
export const tutorApi = {
  overview: (questionId: number) => apiGet<any>(`/api/tutor/question/${questionId}`),
  stepDetail: (stepId: number) => apiGet<any>(`/api/tutor/steps/${stepId}`),
  generate: async (questionId: number, data: { feedback?: string; diagramMode?: string }) => {
    const res = await apiPost<any>(`/api/tutor/question/${questionId}/generate`, data)
    notifyBackgroundTaskRefresh()
    return res
  },
  activate: (versionId: number) => apiPost<void>(`/api/tutor/versions/${versionId}/activate`, {}),
  cancel: async (runId: number) => {
    const res = await apiPost<void>(`/api/tutor/runs/${runId}/cancel`, {})
    notifyBackgroundTaskRefresh()
    return res
  },
  retry: async (runId: number, stepKey?: string) => {
    const res = await apiPost<any>(`/api/tutor/runs/${runId}/retry`, stepKey ? { stepKey } : {})
    notifyBackgroundTaskRefresh()
    return res
  },
  runs: (limit = 80) => apiGet<any[]>(`/api/tutor/runs?limit=${limit}`),
  startBatch: async (data: { questionIds: number[]; feedback?: string; force?: boolean }) => {
    const res = await apiPost<any>('/api/tutor/batch', data)
    notifyBackgroundTaskRefresh()
    return res
  },
  batchDetail: (batchId: number) => apiGet<any>(`/api/tutor/batch/${batchId}`),
  batches: (limit = 10) => apiGet<any[]>(`/api/tutor/batches?limit=${limit}`),
  cancelBatch: async (batchId: number) => {
    const res = await apiPost<any>(`/api/tutor/batch/${batchId}/cancel`, {})
    notifyBackgroundTaskRefresh()
    return res
  },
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
  listRemoteModels: (data: any) => apiPost<string[]>('/api/ai/providers/models', data),
  revealProviderKey: (id: number) => apiPost<{ apiKey: string }>(`/api/ai/providers/${id}/reveal`, {}),
  prompts: (params?: { keyword?: string; groupCode?: string; objectType?: string }) => apiGet<any[]>('/api/ai/prompts', params),
  promptDetail: (id: number) => apiGet<any>(`/api/ai/prompts/${id}`),
  createPromptObject: (data: any) => apiPost<any>('/api/ai/prompts', data),
  updatePromptMeta: (id: number, data: any) => apiPut<any>(`/api/ai/prompts/${id}`, data),
  duplicatePromptObject: (id: number, data: { slotKey?: string; title?: string }) => apiPost<any>(`/api/ai/prompts/${id}/duplicate`, data),
  deletePromptObject: (id: number) => apiDelete(`/api/ai/prompts/${id}`),
  savePromptVersion: (id: number, data: { content: string; userTemplate?: string; variables?: any[]; note?: string; activate?: boolean }) =>
    apiPost<any>(`/api/ai/prompts/${id}/versions`, data),
  promptVersion: (versionId: number) => apiGet<any>(`/api/ai/prompts/versions/${versionId}`),
  activatePromptVersion: (id: number) => apiPost(`/api/ai/prompts/versions/${id}/activate`),
  restorePromptDefault: (id: number) => apiPost<any>(`/api/ai/prompts/${id}/restore-default`, {}),
  testRunPrompt: (data: any) => apiPost<any>('/api/ai/prompts/test-run', data),
  sessions: () => apiGet<any[]>('/api/ai/chat/sessions'),
  createSession: (title?: string, contextViewKey?: string) => apiPost<any>('/api/ai/chat/sessions', { title, contextViewKey }),
  updateSession: (id: number, data: { title?: string; contextViewKey?: string | null }) => apiPut(`/api/ai/chat/sessions/${id}`, data),
  renameSession: (id: number, title: string) => apiPut(`/api/ai/chat/sessions/${id}`, { title }),
  deleteSession: (id: number) => apiDelete(`/api/ai/chat/sessions/${id}`),
  stopChat: (id: number) => apiPost(`/api/ai/chat/sessions/${id}/stop`, {}),
  messages: (id: number) => apiGet<any[]>(`/api/ai/chat/sessions/${id}/messages`),
  sendMessage: (id: number, content: string) => apiPost<any>(`/api/ai/chat/sessions/${id}/messages`, { content }),
}

// 我的 AI 提示词（个人级，所有登录用户可访问，按当前 uid 隔离）
export const promptPersonalApi = {
  overview: () => apiGet<any>('/api/prompts/personal/overview'),
  detail: (slotKey: string) => apiGet<any>(`/api/prompts/personal/slot/${encodeURIComponent(slotKey)}`),
  savePreference: (slotKey: string, data: { extraInstruction: string }) => apiPut<any>(`/api/prompts/personal/slot/${encodeURIComponent(slotKey)}/preference`, data),
  setOverrideEnabled: (slotKey: string, data: { enabled: boolean }) => apiPut<any>(`/api/prompts/personal/slot/${encodeURIComponent(slotKey)}/override-enabled`, data),
  saveVersion: (slotKey: string, data: { content: string; userTemplate?: string; note?: string; activate?: boolean }) =>
    apiPost<any>(`/api/prompts/personal/slot/${encodeURIComponent(slotKey)}/versions`, data),
  version: (versionId: number) => apiGet<any>(`/api/prompts/personal/versions/${versionId}`),
  activateVersion: (versionId: number) => apiPost<any>(`/api/prompts/personal/versions/${versionId}/activate`, {}),
  deleteVersion: (versionId: number) => apiDelete<any>(`/api/prompts/personal/versions/${versionId}`),
  resetAll: (slotKey: string) => apiDelete<any>(`/api/prompts/personal/slot/${encodeURIComponent(slotKey)}`),
  testRun: (data: any) => apiPost<any>('/api/prompts/personal/test-run', data),
}

// 子系统与菜单
export const sysApi = {
  subsystems: (all = false) => apiGet<Subsystem[]>(all ? '/api/subsystems/all' : '/api/subsystems'),
  createSubsystem: (data: any) => apiPost('/api/subsystems', data),
  updateSubsystem: (id: number, data: any) => apiPut(`/api/subsystems/${id}`, data),
  deleteSubsystem: (id: number) => apiDelete(`/api/subsystems/${id}`),
  setSpaceHidden: (id: number, hidden: boolean) => apiPut(`/api/subsystems/${id}/hide`, { hidden }),
  reorderSubsystem: (ids: number[]) => apiPost('/api/subsystems/reorder', { ids }),
  menus: () => apiGet<MenuNode[]>('/api/menus'),
  menusFlat: () => apiGet<MenuNode[]>('/api/menus/flat'),
  createMenu: (data: any) => apiPost('/api/menus', data),
  updateMenu: (id: number, data: any) => apiPut('/api/menus', { ...data, id }),
  deleteMenu: (id: number) => apiDelete(`/api/menus/${id}`),
  reorderMenu: (data: any) => apiPost('/api/menus/reorder', data),
}

// 运维与内容（文件、统计、RBAC、审计；每日一句走独立 dailyApi）
export const opsApi = {
  upload: (file: File, subDir?: string) => {
    const fd = new FormData()
    fd.append('file', file)
    if (subDir) fd.append('subDir', subDir)
    return apiPost<{ url: string; name: string; size: number }>('/api/files/upload', fd)
  },
  stats: () => apiGet<any>('/api/stats/overview'),
  statsDashboard: (scope = 'all') => apiGet<any>('/api/stats/dashboard', { scope }),
  users: () => apiGet<any[]>('/api/users'),
  createUser: (data: any) => apiPost('/api/users', data),
  updateUser: (uid: string, data: any) => apiPut(`/api/users/${uid}`, data),
  resetUserPassword: (uid: string, password: string) => apiPost(`/api/users/${uid}/reset-password`, { password }),
  kickUser: (uid: string) => apiPost(`/api/users/${uid}/kick`, {}),
  /** 管理员立即注销：彻底清理该账号全部数据（不可恢复） */
  purgeUser: (uid: string) => apiPost<any>(`/api/users/${uid}/purge`, {}),
  accountCancelSetting: () => apiGet<any>('/api/users/account-cancel-setting'),
  updateAccountCancelSetting: (coolingDays: number) => apiPut<any>('/api/users/account-cancel-setting', { coolingDays }),
  unlockUser: (uid: string) => apiPost(`/api/users/${uid}/unlock`, {}),
  rbac: () => apiGet<any>('/api/rbac'),
  /** 登录可读的权限字典（短名/说明/能力清单），供个人中心与权限说明复用 */
  permCatalog: () => apiGet<any[]>('/api/permissions/catalog'),
  createRole: (data: any) => apiPost('/api/rbac/roles', data),
  updateRole: (id: number, data: any) => apiPut(`/api/rbac/roles/${id}`, data),
  deleteRole: (id: number) => apiDelete(`/api/rbac/roles/${id}`),
  audit: (params?: any) => apiGet<any>('/api/audit', params),
  auditActions: () => apiGet<any[]>('/api/audit/actions'),
  opsLogs: (type: 'app' | 'out' | 'err' = 'app', lines = 300, file?: string) =>
    apiGet<any>('/api/ops/logs', file ? { type, lines, file } : { type, lines }),
  /** 后台 Worker 最近心跳与运行状态（仅 ops:system / system:admin） */
  opsWorkers: () => apiGet<any>('/api/ops/workers'),
  profileCenter: () => apiGet<any>('/api/profile/center'),
  saveProfile: (data: any) => apiPut('/api/profile', data),
  uploadAvatar: (file: File) => {
    const fd = new FormData()
    fd.append('file', file)
    return apiPost<{ avatarUrl: string }>('/api/profile/avatar', fd)
  },
  clearAvatar: () => apiDelete('/api/profile/avatar'),
}

// 每日一句：公共句库（uid=''）+ 按用户隔离的个人私有句库与抽句偏好
export const dailyApi = {
  today: () => apiGet<any>('/api/daily/today'),
  next: () => apiPost<any>('/api/daily/next', {}),
  prefs: () => apiGet<any>('/api/daily/prefs'),
  savePrefs: (data: any) => apiPut<any>('/api/daily/prefs', data),
  prompts: () => apiGet<any[]>('/api/daily/prompts'),
  categories: () => apiGet<any[]>('/api/daily/categories'),
  saveCategory: (data: any) => apiPost('/api/daily/categories', data),
  batchCategoryEnabled: (ids: number[]) => apiPost<any[]>('/api/daily/categories/batch-enabled', { ids }),
  syncPublicCategories: () => apiPost<any>('/api/daily/categories/sync-public', {}),
  publicCatTags: () => apiGet<any[]>('/api/daily/public-cat-tags'),
  lines: (params?: any) => apiGet<any>('/api/daily/lines', params),
  saveLine: (data: any) => apiPost('/api/daily/lines', data),
  lineDetail: (id: number) => apiGet<any>(`/api/daily/lines/${id}`),
  dedupPrecheck: (text: string, opts?: { silent?: boolean }) => apiPost<any>('/api/daily/dedup/precheck', { text }, opts || { silent: true }),
  batchAddLines: (data: any) => apiPost('/api/daily/lines/batch', data),
  /** 采纳/批量入库前的相似句预检：返回目标句库里近似或完全相同的已有句，供前端确认 */
  similarPreview: (data: { texts: string[]; targetScope?: 'mine' | 'public' }) =>
    apiPost<any>('/api/daily/lines/similar-preview', data, { silent: true }),
  recommendLine: (id: number, action: 'request' | 'cancel') => apiPost<any>(`/api/daily/lines/${id}/recommend`, { action }, action === 'request' ? { silent: true } : {}),
  publishLine: (id: number, data: { categoryCode?: string; autoCheck?: boolean; forceNew?: boolean }) => apiPost<any>(`/api/daily/lines/${id}/publish`, data),
  batchPublishLines: (data: { ids: number[]; categoryCode?: string; autoCheck?: boolean; forceNew?: boolean }) => apiPost<any>('/api/daily/lines/batch-publish', data),
  forkLine: (id: number) => apiPost<any>(`/api/daily/lines/${id}/fork`, {}),
  startGenJob: async (data: { categoryCode?: string; count?: number; theme?: string; targetScope?: 'mine' | 'public' }) => {
    const res = await apiPost<any>('/api/daily/gen/jobs', data)
    notifyBackgroundTaskRefresh()
    return res
  },
  latestGenJob: () => apiGet<any>('/api/daily/gen/jobs/latest', undefined, { silent: true }),
  genJob: (jobKey: string) => apiGet<any>(`/api/daily/gen/jobs/${encodeURIComponent(jobKey)}`, undefined, { silent: true }),
  markGenJobSeen: (jobKey: string) => apiPost<void>(`/api/daily/gen/jobs/${encodeURIComponent(jobKey)}/seen`, {}, { silent: true }),
  patchGenJob: (data: { jobId: string; updates: Array<{ origText: string; text: string; adopted?: boolean; exists?: boolean }> }) =>
    apiPost<void>(`/api/daily/gen/jobs/${encodeURIComponent(data.jobId)}/adopted`, { updates: data.updates }, { silent: true }),
  parsePreview: (text: string, categoryCode?: string, targetScope?: 'mine' | 'public') => apiPost<any>('/api/daily/parse/preview', { text, categoryCode, targetScope }),
  check: (data?: any) => apiPost<any>('/api/daily/check', data || {}),
  verify: (data: { id: number; verified: boolean; checkNote?: string; targetScope?: 'mine' | 'public' }) => apiPost<any>('/api/daily/verify', data),
  submitFeedback: (id: number, data: { verdict: 'ok' | 'suspect'; note?: string }) => apiPost<any>(`/api/daily/lines/${id}/feedback`, data),
  withdrawFeedback: (id: number) => apiDelete<any>(`/api/daily/lines/${id}/feedback`),
  resolveFeedback: (id: number, data: { action: 'adopt' | 'reject' | 'close'; checkNote?: string; reason?: string; note?: string }) => apiPost<any>(`/api/daily/lines/${id}/feedback/resolve`, data),
  checkAdvice: (id: number) => apiPost<any>(`/api/daily/lines/${id}/check-advice`, {}),
}

// 收藏与笔记：个人级、与题目绑定、不属于任何空间（不传 scope / space）
export const favApi = {
  overview: (params?: any) => apiGet<any>('/api/fav/overview', params),
  items: (params?: any) => apiGet<any>('/api/fav/items', params),
  questionFolders: (questionId: number) => apiGet<any>(`/api/fav/question-folders/${questionId}`),
  setQuestionFolders: (questionId: number, folderIds: number[]) => apiPost<any>('/api/fav/items/set-folders', { questionId, folderIds }),
  createFolder: (data: any) => apiPost<any>('/api/fav/folders', data),
  updateFolder: (id: number, data: any) => apiPut<any>(`/api/fav/folders/${id}`, data),
  deleteFolder: (id: number) => apiDelete<any>(`/api/fav/folders/${id}`),
  reorderFolders: (items: any[]) => apiPost('/api/fav/folders/reorder', { items }),
  addItems: (folderIds: number[], questionIds: number[]) => apiPost<any>('/api/fav/items/add', { folderIds, questionIds }),
  removeItems: (folderId: number, questionIds: number[]) => apiPost<any>('/api/fav/items/remove', { folderId, questionIds }),
  unstar: (questionIds: number[]) => apiPost<any>('/api/fav/items/unstar', { questionIds }),
  toView: (data: any) => apiPost<any>('/api/fav/to-view', data),
}


export const noteApi = {
  overview: () => apiGet<any>('/api/note/overview'),
  list: (params?: any) => apiGet<any>('/api/note/list', params),
  detail: (id: number) => apiGet<any>(`/api/note/${id}`),
  save: (data: any) => apiPost<any>('/api/note', data),
  remove: (id: number) => apiDelete<any>(`/api/note/${id}`),
  byQuestion: (questionId: number) => apiGet<any[]>(`/api/note/by-question/${questionId}`),
}

// 错题复现全局进度（取消轮次：错题池 / 研习卷 / 题库共用同一题的一份全局四态）
export const drillRoundApi = {
  candidates: (params?: { subject?: string; sourceType?: string; sourceId?: number | null }) =>
    apiGet<any>('/api/drill/candidates', params),
  items: (params?: { subject?: string; sourceType?: string; sourceId?: number | null }) =>
    apiGet<any>('/api/drill/items', params),
  saveDraft: (questionId: number, userAnswer: string, baseAttemptId?: number | null) =>
    apiPut<any>(`/api/drill/items/${questionId}/draft`, { userAnswer, baseAttemptId: baseAttemptId ?? null }),
  // 选题重刷（批量）：只对已复现题重置为「未复现」
  openReanswer: (data: { questionIds: number[] }) =>
    apiPost<any>('/api/drill/reanswer', data),
  // 重新作答（单题）：只暂时清空作答框进入重答草稿态，提交前不改四态
  startReanswer: (questionId: number) => apiPost<any>('/api/drill/reanswer/start', { questionId }),
  cancelReanswer: (questionId: number) => apiPost<any>('/api/drill/reanswer/cancel', { questionId }),
  submitGrade: (data: { questionId: number; userAnswer?: string; useAi?: boolean; score?: number; sourceType?: string; sourceId?: number | null }) =>
    apiPost<any>('/api/drill/submit-grade', data),
  submitSkip: (questionId: number, userAnswer?: string) =>
    apiPost<any>('/api/drill/submit-skip', { questionId, userAnswer: userAnswer ?? '' }),
  unskip: (questionId: number) =>
    apiPost<any>('/api/drill/unskip', { questionId }),
  exportPdf: (data: { subject?: string; sourceType?: string; sourceId?: number | null; questionIds?: number[] }) =>
    apiPost<any>('/api/drill/export-pdf', data),
}
// 错题池（池成员唯一事实表，按科目管理）
export const poolApi = {
  summary: (scope?: string) => apiGet<any>('/api/pool/summary', scope ? { scope } : undefined),
  items: (params?: { scope?: string; status?: string; state?: string; kw?: string; page?: number; size?: number }) =>
    apiGet<{ total: number; page: number; size: number; list: any[] }>('/api/pool/items', params),
}

// 知识库空间：文档、分块、检索、业务索引
export const kbApi = {
  overview: () => apiGet<any>('/api/kb/overview'),
  docs: (params?: { scope?: string; keyword?: string; subsystemId?: number; folder?: string; folderId?: number; page?: number; size?: number }) =>
    apiGet<{ total: number; page: number; size: number; items: any[] }>('/api/kb/docs', params),
  /** 目录树（扁平返回，前端按 parentId 组装层级） */
  folders: () => apiGet<any[]>('/api/kb/folders'),
  createFolder: (parentId: number | null, name: string) => apiPost<any>('/api/kb/folders', { parentId, name }),
  renameFolder: (id: number, name: string) => apiPut<any>(`/api/kb/folders/${id}`, { name }),
  deleteFolder: (id: number) => apiDelete<any>(`/api/kb/folders/${id}`),
  moveFolder: (id: number, parentId: number | null) => apiPost<any>(`/api/kb/folders/${id}/move`, { parentId }),
  moveDoc: (id: number, folderId: number | null) => apiPost<any>(`/api/kb/docs/${id}/move`, { folderId }),
  doc: (id: number) => apiGet<any>(`/api/kb/docs/${id}`),
  chunks: (id: number) => apiGet<any[]>(`/api/kb/docs/${id}/chunks`),
  createDoc: (data: { title: string; contentMd: string; labels?: string[]; scope?: 'USER' | 'SYSTEM' }) => apiPost<any>('/api/kb/docs', data),
  updateDoc: (id: number, data: { title?: string; contentMd?: string }) => apiPut<any>(`/api/kb/docs/${id}`, data),
  deleteDoc: (id: number) => apiDelete(`/api/kb/docs/${id}`),
  uploadDoc: (file: File, scope: 'USER' | 'SYSTEM' = 'USER', folder?: string, folderId?: number | null, onUploadProgress?: (percent: number) => void) => {
    const fd = new FormData()
    fd.append('file', file)
    fd.append('scope', scope)
    if (folder) fd.append('folder', folder)
    if (folderId) fd.append('folderId', String(folderId))
    // 500MB 大文件在慢网络下耗时可能远超默认 180s，这里不设客户端超时并回传真实上传百分比
    return apiPost<any>('/api/kb/docs/upload', fd, {
      timeout: 0,
      onUploadProgress: (e: any) => {
        if (onUploadProgress && e?.total) onUploadProgress(Math.min(100, Math.max(0, Math.round((e.loaded * 100) / e.total))))
      },
    })
  },
  reparse: (id: number) => apiPost<any>(`/api/kb/docs/${id}/reparse`, {}),
  search: (params: { q: string; scope?: string; limit?: number }) =>
    apiGet<{ total: number; items: any[] }>('/api/kb/search', params),
  sources: () => apiGet<any>('/api/kb/sources'),
  sync: (kind: 'INCR' | 'FULL') => apiPost<any>('/api/kb/sync', { kind }),
  jobs: () => apiGet<any[]>('/api/kb/jobs'),
  // 多用户协同（切片 20 / V93）：共享授权与公开审核
  shareOptions: () => apiGet<{ roles: any[]; users: any[] }>('/api/kb/share/options'),
  shares: (id: number) => apiGet<{ items: any[] }>(`/api/kb/docs/${id}/shares`),
  addShare: (id: number, data: { granteeType: 'USER' | 'ROLE'; granteeId: string; permission: 'READ' | 'WRITE' }) =>
    apiPost<{ items: any[] }>(`/api/kb/docs/${id}/shares`, data),
  removeShare: (id: number, shareId: number) =>
    apiDelete<{ items: any[] }>(`/api/kb/docs/${id}/shares/${shareId}`),
  requestPublish: (id: number, note?: string) =>
    apiPost<any>(`/api/kb/docs/${id}/publish-request`, { note }),
  publishRequests: (state?: string) =>
    apiGet<{ items: any[] }>('/api/kb/publish-requests', state ? { state } : undefined),
  reviewPublish: (id: number, approve: boolean, note?: string) =>
    apiPost<any>(`/api/kb/publish-requests/${id}/review`, { approve, note }),
}

// AI 能力与记忆：能力清单、影响面预览、执行、审计、长期记忆
export const aiActionApi = {
  capabilities: () => apiGet<any[]>('/api/ai/capabilities'),
  preview: (key: string, args: any) => apiPost<any>('/api/ai/actions/preview', { key, args }),
  execute: (key: string, args: any, confirmed = false, sessionId?: number) =>
    apiPost<any>('/api/ai/actions/execute', { key, args, confirmed, sessionId }),
  logs: (limit = 50) => apiGet<any[]>('/api/ai/actions/logs', { limit }),
  memory: (includeInvalid = false) => apiGet<any[]>('/api/ai/memory', { includeInvalid }),
  remember: (data: { content: string; memoryType?: string; kind?: string; weight?: number; confidence?: number; purposeMask?: string; supersedes?: number; sessionId?: number }) =>
    apiPost<any>('/api/ai/memory', data),
  updateMemory: (id: number, data: { content?: string; weight?: number; confidence?: number; memoryType?: string; purposeMask?: string }) => apiPut(`/api/ai/memory/${id}`, data),
  forgetMemory: (id: number) => apiDelete(`/api/ai/memory/${id}`),
  pauseMemory: (id: number, paused: boolean) => apiPost(`/api/ai/memory/${id}/pause`, { paused }),
  confirmMemory: (id: number) => apiPost<any>(`/api/ai/memory/${id}/confirm`, {}),
}

// AI 行动 V2：冻结意图 + 用户确认令牌 + 幂等执行（替代 V1 的 confirmed 布尔量）
export type ActionExecStatus =
  | 'EXECUTED' | 'ALREADY_EXECUTED' | 'NEED_CONFIRM' | 'STALE' | 'REJECTED' | 'FAILED' | 'PARTIAL'

export interface ActionV2Outcome {
  status: ActionExecStatus
  intentId?: number
  argsHash?: string
  idempotencyKey?: string
  risk?: number
  needConfirm?: boolean
  preview?: Record<string, any>
  result?: Record<string, any>
  error?: string
  confirmationToken?: string
  expiresAt?: number
  undoBatchCode?: string
}

export const aiActionV2Api = {
  // 预演并冻结意图：L0/L1 直接返回服务端签发的令牌，L2/L3 需先 confirm
  preview: (key: string, args: Record<string, any>, idempotencyKey?: string, sessionId?: number) =>
    apiPost<ActionV2Outcome>('/api/ai/v2/actions/preview', { key, args, idempotencyKey, sessionId }),
  // 用户确认动作换取短期一次性令牌（模型不能代替用户确认）
  confirm: (intentId: number, argsHash: string) =>
    apiPost<ActionV2Outcome>('/api/ai/v2/actions/confirm', { intentId, argsHash }),
  execute: (data: {
    intentId?: number
    confirmationToken?: string
    args: Record<string, any>
    idempotencyKey?: string
    sessionId?: number
  }) => apiPost<ActionV2Outcome>('/api/ai/v2/actions/execute', data),
  // 响应丢失后查询真实状态，不重复提交
  inspect: (intentId: number) => apiGet<Record<string, any>>(`/api/ai/v2/actions/intents/${intentId}`),
}

// AI 运行 V2：持久化受控 DAG、事件游标恢复、确认令牌写步骤（切片 3）
export type AiRunState =
  | 'DRAFT' | 'PLANNING' | 'WAITING_CONFIRM' | 'WAITING_INPUT' | 'RUNNING'
  | 'SUCCESS' | 'FAILED' | 'PARTIAL' | 'CANCELLED'

export interface AiRunHandle {
  runId: number
  kind: string
  uid: string
  state: AiRunState
  projection?: 'RUNNING' | 'SUCCESS' | 'FAILED' | 'PARTIAL'
  progress: number
  currentStep?: string
  resultRef?: string
  error?: string
  version: number
  partial: boolean
}

export interface AiRunStepView {
  ord: number
  key: string
  capabilityKey: string | null
  state: 'PENDING' | 'RUNNING' | 'WAITING_CONFIRM' | 'SUCCESS' | 'FAILED' | 'SKIPPED'
  intentId: number | null
  argsHash: string
  attempts: number
  error: string | null
  output: Record<string, any> | null
}

export interface AiRunDetail extends AiRunHandle {
  title: string
  context: Record<string, any>
  traceId?: string
  retrievalId?: string | null
  createdAt?: string
  finishedAt?: string
  steps: AiRunStepView[]
}

export interface AiRunEventItem {
  id: number
  type: string
  payload: Record<string, any>
  createdAt?: string
}

export interface AiRunEventsPage {
  events: AiRunEventItem[]
  nextSince: number
  state: AiRunState
  progress: number
}

export const aiRunV2Api = {
  create: (data: {
    kind?: string
    intent?: string
    title?: string
    context?: Record<string, any>
    idempotencyKey?: string
  }) => apiPost<AiRunHandle>('/api/ai/v2/runs', data),
  detail: (id: number) => apiGet<AiRunDetail>(`/api/ai/v2/runs/${id}`),
  // since 为上一批最后一条事件 id（全局自增游标），断线后从 nextSince 继续
  events: (id: number, since = 0) => apiGet<AiRunEventsPage>(`/api/ai/v2/runs/${id}/events`, { since }),
  confirm: (id: number, argsHash: string) =>
    apiPost<AiRunDetail>(`/api/ai/v2/runs/${id}/confirm`, { argsHash }),
  cancel: (id: number) => apiPost<AiRunHandle>(`/api/ai/v2/runs/${id}/cancel`),
  retry: (id: number, allowUnknownRetry = false) =>
    apiPost<AiRunHandle>(`/api/ai/v2/runs/${id}/retry`, allowUnknownRetry ? { allowUnknownRetry: true } : {}),
}

// 知识库 V2：混合检索、异步同步任务与引用重新鉴权（切片 2）
export type KnowledgeStatus =
  | 'READY' | 'NO_EVIDENCE' | 'DEGRADED_LEXICAL' | 'UNAVAILABLE' | 'NO_PERMISSION' | 'DISABLED'

export interface KbV2Hit {
  no: string
  chunkId: number
  docId: number
  revisionId?: number
  docTitle: string
  heading: string
  snippet: string
  refType: string
  refId?: string | null
  refName?: string | null
  score: number
}

export interface KbV2SearchResult {
  status: KnowledgeStatus
  retrievalId: string | null
  vectorGateway: string
  degradation?: string
  total: number
  items: KbV2Hit[]
}

export const kbV2Api = {
  // 返回 retrievalId 与明确知识状态；降级时 UI 不得声称使用了完整混合检索
  search: (data: { q: string; scope?: string; subsystemId?: number; limit?: number; knowledgeEnabled?: boolean }) =>
    apiPost<KbV2SearchResult>('/api/kb/v2/search', data),
  // 落 outbox 并返回 jobId；Worker 按租约认领
  createSyncJob: (docId: number, kind?: 'UPSERT' | 'REBUILD') =>
    apiPost<Record<string, any>>('/api/kb/v2/sync-jobs', { docId, kind }),
  syncJob: (id: number) => apiGet<Record<string, any>>(`/api/kb/v2/sync-jobs/${id}`),
  tick: () => apiPost<Record<string, any>>('/api/kb/v2/worker/tick', {}),
  // 引用只认 retrievalId + 编号，服务端重新鉴权
  reference: (retrievalId: string, no: number) =>
    apiGet<Record<string, any>>(`/api/kb/v2/references/${encodeURIComponent(retrievalId)}/${no}`),
  restore: (docId: number) => apiPost<Record<string, any>>(`/api/kb/v2/docs/${docId}/restore`, {}),
  purge: (max?: number) => apiPost<Record<string, any>>('/api/kb/v2/purge', { max }),
  // 切片 20：索引与解析健康状态、全量重建（含业务自动索引）
  status: () => apiGet<Record<string, any>>('/api/kb/v2/status'),
  reindex: (includeBusiness = true) =>
    apiPost<Record<string, any>>('/api/kb/v2/reindex', { includeBusiness }),
}

// 学习闭环 V2（切片 4）：证据化薄弱诊断、确认制学习计划；新计划确认统一走 aiRunV2Api（kind=study_plan）
export interface MasteryEvidence {
  questionId: number
  sessionId: number
  itemId: number
  got: number
  max: number
  isOk: number
  judgedAt?: string
  qType?: string
  stemBrief?: string
}

export interface MasteryItem {
  kpKey: string
  subjectCode: string
  chapterName: string
  attempts: number
  questionCount: number
  correctCnt?: number
  avgScoreRatio: number | null
  masteryScore: number | null
  prevMasteryScore?: number | null
  delta?: number | null
  status: 'INSUFFICIENT' | 'WEAK' | 'STEADY' | 'MASTERED' | string
  statusLabel: string
  confidence: string
  evidence: MasteryEvidence[]
  aiSummary?: string | null
  version?: number
  lastReviewAt?: string
  assessmentNote?: string
}

export interface StudyPlanSummary {
  id: number
  runId?: number | null
  title: string
  goal: string
  state: string
  itemCount: number
  confirmedAt?: string
}

export interface StudyPlanDetail extends StudyPlanSummary {
  createdAt?: string
  items: Array<{
    id: number
    questionId: number
    qid?: string
    qType?: string
    stemBrief?: string
    kpKey?: string
    reason: string
    evidence: Record<string, any>
    status: string
    priority: number
  }>
}

export const learningV2Api = {
  mastery: () => apiGet<{ items: MasteryItem[]; uncertaintyNote: string }>('/api/ai/v2/mastery'),
  recomputeMastery: () => apiPost<{ items: MasteryItem[] }>('/api/ai/v2/mastery/recompute', {}),
  diagnose: (data?: { kpKeys?: string[]; useAi?: boolean }) =>
    apiPost<{ items: MasteryItem[]; aiDiagnosed: boolean; aiError?: string | null; droppedCitations: number; uncertaintyNote: string }>(
      '/api/ai/v2/mastery/diagnose', data || {}),
  review: () => apiPost<{ items: MasteryItem[]; reviewedAt: string; weakCount: number; insufficientCount: number }>(
    '/api/ai/v2/mastery/review', {}),
  plans: () => apiGet<{ items: StudyPlanSummary[] }>('/api/ai/v2/plans'),
  planDetail: (id: number) => apiGet<StudyPlanDetail>(`/api/ai/v2/plans/${id}`),
  markItem: (planId: number, itemId: number, status: 'PENDING' | 'DONE' | 'SKIPPED') =>
    apiPost<StudyPlanDetail>(`/api/ai/v2/plans/${planId}/items/${itemId}/status`, { status }),
}

// 统一 RunHandle 门面（切片 4，方案 7.1）：存量精讲/每日一句与通用 AI run 同一视图，不另建任务中心
export const unifiedRunApi = {
  get: (kind: string, id: string | number) =>
    apiGet<Record<string, any>>(`/api/ai/v2/run-handles/${encodeURIComponent(kind)}/${encodeURIComponent(String(id))}`),
  cancel: (kind: string, id: string | number) =>
    apiPost<Record<string, any>>(`/api/ai/v2/run-handles/${encodeURIComponent(kind)}/${encodeURIComponent(String(id))}/cancel`, {}),
  retry: (kind: string, id: string | number, allowUnknownRetry = false) =>
    apiPost<Record<string, any>>(`/api/ai/v2/run-handles/${encodeURIComponent(kind)}/${encodeURIComponent(String(id))}/retry`,
      allowUnknownRetry ? { allowUnknownRetry: true } : {}),
}

// 统一追踪查询与离线评测（切片 4）
export const aiTraceApi = {
  byTraceId: (traceId: string) => apiGet<Record<string, any>>('/api/ai/v2/traces', { traceId }),
  bySession: (sessionId: number) => apiGet<Record<string, any>>('/api/ai/v2/traces', { sessionId }),
  byTutorRun: (tutorRunId: number) => apiGet<Record<string, any>>('/api/ai/v2/traces', { tutorRunId }),
  byRun: (runId: number) => apiGet<Record<string, any>>('/api/ai/v2/traces', { runId }),
}

export const aiEvalApi = {
  run: (kind: 'OBJECTIVE_GRADING' | 'CAPABILITY_SAFETY' | 'OFFLINE_SUITE') =>
    apiPost<Record<string, any>>('/api/ai/v2/evaluations', { kind }),
  list: () => apiGet<{ items: any[] }>('/api/ai/v2/evaluations'),
  detail: (id: number) => apiGet<Record<string, any>>(`/api/ai/v2/evaluations/${id}`),
}

// 灰度发布与回滚（切片 17 / 20 界面接入）：仅系统管理员
export const aiRolloutApi = {
  overview: () => apiGet<Record<string, any>>('/api/ai/v2/rollout'),
  promptVersions: (slotKey: string) =>
    apiGet<{ items: any[] }>(`/api/ai/v2/rollout/prompt/${encodeURIComponent(slotKey)}/versions`),
  canary: (slotKey: string, data: { versionId: number; percent: number; canaryUids?: string[] }) =>
    apiPost<Record<string, any>>(`/api/ai/v2/rollout/prompt/${encodeURIComponent(slotKey)}/canary`, data),
  stopCanary: (slotKey: string) =>
    apiPost<Record<string, any>>(`/api/ai/v2/rollout/prompt/${encodeURIComponent(slotKey)}/stop`, {}),
  switchPointer: (slotKey: string, data: { versionId: number; action: 'SWITCH' | 'PROMOTE' | 'ROLLBACK' }) =>
    apiPost<Record<string, any>>(`/api/ai/v2/rollout/prompt/${encodeURIComponent(slotKey)}/switch`, data),
  // 通用维度（切片 21）：MODEL / EMBEDDING / RETRIEVAL / CAPABILITY_SCHEMA
  dimensionVersions: (dimension: string) =>
    apiGet<{ dimension: string; items: any[] }>(`/api/ai/v2/rollout/dimension/${encodeURIComponent(dimension)}/versions`),
  dimensionCreateVersion: (dimension: string, data: { versionKey: string; title?: string; note?: string; config?: Record<string, any> }) =>
    apiPost<Record<string, any>>(`/api/ai/v2/rollout/dimension/${encodeURIComponent(dimension)}/versions`, data),
  dimensionCanary: (dimension: string, data: { versionKey: string; percent: number; canaryUids?: string[] }) =>
    apiPost<Record<string, any>>(`/api/ai/v2/rollout/dimension/${encodeURIComponent(dimension)}/canary`, data),
  dimensionStopCanary: (dimension: string) =>
    apiPost<Record<string, any>>(`/api/ai/v2/rollout/dimension/${encodeURIComponent(dimension)}/stop`, {}),
  dimensionSwitchPointer: (dimension: string, data: { versionKey: string; action: 'SWITCH' | 'ROLLBACK' }) =>
    apiPost<Record<string, any>>(`/api/ai/v2/rollout/dimension/${encodeURIComponent(dimension)}/switch`, data),
}

// 我的科目与固定题型字典
export const dictApi = {
  subjectsManage: () => apiGet<any[]>('/api/dict/my-subjects/manage'),
  createSubject: (data: { name: string; tagType?: string; sortOrder?: number }) =>
    apiPost('/api/dict/my-subjects', data),
  updateSubject: (code: string, data: { name?: string; tagType?: string; sortOrder?: number }) =>
    apiPut(`/api/dict/my-subjects/${encodeURIComponent(code)}`, data),
  deleteSubject: (code: string) => apiDelete(`/api/dict/my-subjects/${encodeURIComponent(code)}`, { silent: true }),
}



