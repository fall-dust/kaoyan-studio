export interface Bank {
  id: number
  code: string
  name: string
  kind: 'WRONG' | 'PAPER' | 'CUSTOM'
  groupId: number | null
  paperId: number | null
  color?: string
  descr?: string
  builtin?: boolean
  sortOrder?: number
  questionCount?: number
  scopeType?: string
  uid?: string | null
}

export interface BankGroup {
  id: number
  name: string
  color?: string
  collapsed?: boolean
  sortOrder?: number
  uid?: string
  scopeType?: string
}

export interface TagItem {
  id: number
  name: string
  categoryId: number
  categoryName?: string
  color?: string
}

export interface TagCategory {
  id: number
  name: string
  color?: string
  sortOrder?: number
}

export interface QuestionItem {
  id: number
  qid: string
  qType: 'choice' | 'fill' | 'essay' | string
  section?: string
  part?: string
  subNo?: string
  chapterName?: string
  bookName?: string
  maxScore?: number
  stemMd: string
  opts?: any[]
  answerMd?: string
  analysisMd?: string
  figures?: any
  modules?: any
  meta?: any
  sourceNote?: string
  qrev?: number
  updatedAt?: string
  tags?: TagItem[]
  myMeta?: { starred?: boolean; inPool?: boolean; poolManualOut?: boolean; personalNote?: string; chapterOverride?: string }
  first?: { graded: boolean; isOk?: boolean; score?: number; userAnswer?: string; gradedAt?: string }
  drillStatus?: 'UNSEEN' | 'OK' | 'WRONG' | 'SKIP' | string
  bankRefs?: { id: number; name: string; kind: string }[]
  [key: string]: any
}

export interface PaperItem {
  id: number
  code: string
  title: string
  year?: number | null
  category?: string
  headline?: string
  fullScore?: number
  qCount?: number
  viewKey?: string
  scoreRuleJson?: any
  extraJson?: any
  [key: string]: any
}

export interface ViewItem {
  id: number
  viewKey: string
  name: string
  icon?: string
  renderer?: string
  kind?: string
  subsystemId?: number
  paperId?: number | null
  config?: any
  enabled?: boolean
  sortOrder?: number
  questionCount?: number
  mountedBanks?: number | any[]
  mountedBankCount?: number
  [key: string]: any
}

export interface MenuNode {
  id: number
  subsystemId?: number
  parentId?: number | null
  title: string
  shortLabel?: string
  icon?: string
  viewKey?: string
  nodeType?: 'GROUP' | 'MENU' | string
  hidden?: boolean
  sortOrder?: number
  children?: MenuNode[]
  [key: string]: any
}

export interface Subsystem {
  id: number
  code: string
  name: string
  icon?: string
  color?: string
  descr?: string
  parentId?: number | null
  enabled?: boolean
  sortOrder?: number
  [key: string]: any
}

export interface UserInfo {
  uid: string
  username: string
  displayName: string
  permissions: string[]
  roles: string[]
  mustChange?: boolean
}

export interface UndoItem {
  batchCode: string
  summary: string
  secondsLeft: number
  createdAt?: string
}
