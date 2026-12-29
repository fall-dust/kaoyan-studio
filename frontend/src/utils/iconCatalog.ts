import {
  Menu, Folder, FolderOpen, Circle, FileText, LayoutGrid, Database, Cpu, Sigma, BookOpen, LayoutDashboard,
  Sparkles, Wand2, NotebookPen, ChartColumn, RotateCcw, Layers, Library, Palette, Settings, Users, Shield,
  MessageSquare, Search, Plus, Trash2, Pencil, Undo2, Upload, Download, X, Check, ChevronRight, ChevronDown,
  ChevronLeft, FolderPlus, FolderInput, FolderOutput, BookMarked, FileQuestion, ListChecks, PanelLeft, Sun, Moon,
  LogOut, KeyRound, Paperclip, Eye, EyeOff, Send, Pin, Star, Tag, Clock, AlertTriangle, GripVertical, Copy, MoveRight,
  SquarePen, RefreshCw, Home, Inbox, FileSpreadsheet, FileDown, ArrowLeft, Maximize2, Minimize2, Filter,
  Bookmark, Play, Pause, SquareCheck, CircleCheck, CircleX, SkipForward, Info, Link2, Lock, Unlock, Save,
  MoreHorizontal, ChevronUp, Ellipsis, Archive, GraduationCap, Target, ListOrdered, Flag, Compass, ArrowUp, ArrowDown,
  ThumbsUp, Heart, ImagePlus,
  // 扩充进图标选择器的新增 Lucide 图标
  LibraryBig, BookCopy, ScrollText, Calculator, Atom, School, PenTool, Highlighter, BrainCircuit,
  FolderKanban, List, ListTodo, Blocks, Puzzle,
  LineChart, PieChart, TrendingUp, Crosshair, Rocket, Zap, Flame, Timer, Hourglass, Calendar, CalendarCheck,
  Award, Medal, Trophy,
  User, ShieldCheck, Bot, Bell, Box, Camera,
} from '@lucide/vue'

export type IconCategory = 'study' | 'organize' | 'chart' | 'mark' | 'func' | 'action'

export const ICON_CATEGORIES: { key: IconCategory | 'all'; label: string }[] = [
  { key: 'all', label: '全部' },
  { key: 'study', label: '学习题卷' },
  { key: 'organize', label: '组织视图' },
  { key: 'chart', label: '数据目标' },
  { key: 'mark', label: '标记激励' },
  { key: 'func', label: '功能设置' },
  { key: 'action', label: '通用操作' },
]

export interface IconCatalogItem {
  name: string
  label: string
  category: IconCategory
  keywords?: string
}

/** AppIcon 与 IconPicker 共用的完整组件注册表：保证选择器预览与实际渲染 100% 一致 */
export const ICON_COMPONENTS: Record<string, any> = {
  Menu, Folder, FolderOpen, Circle, FileText, LayoutGrid, Database, Cpu, Sigma, BookOpen, LayoutDashboard,
  Sparkles, Wand2, NotebookPen, ChartColumn, RotateCcw, Layers, Library, Palette, Settings, Users, Shield,
  MessageSquare, Search, Plus, Trash2, Pencil, Undo2, Upload, Download, X, Check, ChevronRight, ChevronDown,
  ChevronLeft, FolderPlus, FolderInput, FolderOutput, BookMarked, FileQuestion, ListChecks, PanelLeft, Sun, Moon,
  LogOut, KeyRound, Paperclip, Eye, EyeOff, Send, Pin, Star, Tag, Clock, AlertTriangle, GripVertical, Copy, MoveRight,
  SquarePen, RefreshCw, Home, Inbox, FileSpreadsheet, FileDown, ArrowLeft, Maximize2, Minimize2, Filter,
  Bookmark, Play, Pause, SquareCheck, CircleCheck, CircleX, SkipForward, Info, Link2, Lock, Unlock, Save,
  MoreHorizontal, ChevronUp, Ellipsis, Archive, GraduationCap, Target, ListOrdered, Flag, Compass, ArrowUp, ArrowDown,
  ThumbsUp, Heart, ImagePlus,
  LibraryBig, BookCopy, ScrollText, Calculator, Atom, School, PenTool, Highlighter, BrainCircuit,
  FolderKanban, List, ListTodo, Blocks, Puzzle,
  LineChart, PieChart, TrendingUp, Crosshair, Rocket, Zap, Flame, Timer, Hourglass, Calendar, CalendarCheck,
  Award, Medal, Trophy,
  User, ShieldCheck, Bot, Bell, Box, Camera,
  // 历史英文别名兜底（保持既有外观不变）
  Dashboard: LayoutDashboard, ChartBar: ChartColumn, BarChart: ChartColumn, BarChart3: ChartColumn,
  File: FileText, Doc: FileText, BotMessage: MessageSquare, Robot: Sparkles, Magic: Wand2,
  Edit: Pencil, Edit3: SquarePen, Delete: Trash2, PlusCircle: Plus, ListMenu: Menu, Grid: LayoutGrid,
  Card: LayoutGrid, Note: NotebookPen, StickyNote: NotebookPen, Brain: Sparkles,
  CheckCircle2: CircleCheck,
}

/** 历史数据里 icon='Circle' 一直渲染为书签图标，保留该默认外观兼容；选择器不提供名为 Circle 的歧义项 */
export function resolveIconComponent(name?: string | null): any {
  const n = (name || '').trim() || 'Bookmark'
  if (n === 'Circle' || n === 'circle') return Bookmark
  return ICON_COMPONENTS[n] || ICON_COMPONENTS[n.charAt(0).toUpperCase() + n.slice(1)] || Bookmark
}

/** 供用户直接挑选的标准图标项（全部为真实注册图标，不含历史兼容别名） */
export const ICON_ITEMS: IconCatalogItem[] = [
  // 学习题卷
  { name: 'BookOpen', label: '翻开的书', category: 'study', keywords: 'book 书 课本 教材 阅读' },
  { name: 'Library', label: '图书馆', category: 'study', keywords: 'library 书库 书架 藏书' },
  { name: 'LibraryBig', label: '大书库', category: 'study', keywords: 'library 书架 书墙' },
  { name: 'BookMarked', label: '书签书卷', category: 'study', keywords: 'bookmark 书 书签' },
  { name: 'BookCopy', label: '成套资料', category: 'study', keywords: 'books 多本 丛书 资料' },
  { name: 'NotebookPen', label: '笔记本', category: 'study', keywords: 'note 笔记 记录 本子' },
  { name: 'FileText', label: '文稿', category: 'study', keywords: 'file doc 文档 文本 卷子' },
  { name: 'ScrollText', label: '长卷轴', category: 'study', keywords: 'scroll 长文 文章 卷轴' },
  { name: 'FileQuestion', label: '题目卷', category: 'study', keywords: 'question 题目 问答 问号 试卷' },
  { name: 'FileSpreadsheet', label: '表格卷', category: 'study', keywords: 'excel sheet 表格 清单' },
  { name: 'Sigma', label: '数学公式', category: 'study', keywords: 'math 数学 求和 公式' },
  { name: 'Calculator', label: '计算器', category: 'study', keywords: 'calc 计算 算术 数学' },
  { name: 'Atom', label: '原子科学', category: 'study', keywords: 'atom 物理 科学 理科' },
  { name: 'Cpu', label: '芯片', category: 'study', keywords: 'chip 计算机 算法 硬件 408' },
  { name: 'GraduationCap', label: '学位帽', category: 'study', keywords: 'grad 毕业 考研 学习' },
  { name: 'School', label: '学校', category: 'study', keywords: 'school 学院 校园' },
  { name: 'PenTool', label: '钢笔', category: 'study', keywords: 'pen 书写 笔尖' },
  { name: 'Highlighter', label: '荧光笔', category: 'study', keywords: 'highlight 标记 划重点' },
  { name: 'BrainCircuit', label: '思维脑图', category: 'study', keywords: 'brain 思维 大脑 逻辑 记忆' },
  { name: 'Database', label: '数据库', category: 'study', keywords: 'db 数据 存储 数据库' },

  // 组织视图
  { name: 'Folder', label: '文件夹', category: 'organize', keywords: 'folder 目录 分组' },
  { name: 'FolderOpen', label: '展开文件夹', category: 'organize', keywords: 'folder 目录 打开' },
  { name: 'FolderPlus', label: '新建文件夹', category: 'organize', keywords: 'folder add 新增 分组' },
  { name: 'FolderKanban', label: '看板分组', category: 'organize', keywords: 'kanban 看板 项目 分组' },
  { name: 'LayoutGrid', label: '四宫格', category: 'organize', keywords: 'grid 网格 布局 卡片' },
  { name: 'LayoutDashboard', label: '工作台', category: 'organize', keywords: 'dashboard 仪表盘 总览 面板' },
  { name: 'Layers', label: '图层', category: 'organize', keywords: 'layers 层级 叠层 堆叠' },
  { name: 'List', label: '列表', category: 'organize', keywords: 'list 清单 条目 三横线' },
  { name: 'ListOrdered', label: '有序列表', category: 'organize', keywords: 'order 编号 排序 序号' },
  { name: 'ListTodo', label: '待办清单', category: 'organize', keywords: 'todo 待办 任务 计划' },
  { name: 'ListChecks', label: '勾选清单', category: 'organize', keywords: 'check 核对 清单 任务' },
  { name: 'Menu', label: '菜单', category: 'organize', keywords: 'menu 菜单 横线' },
  { name: 'Inbox', label: '收件箱', category: 'organize', keywords: 'inbox 收集 收纳' },
  { name: 'Archive', label: '归档箱', category: 'organize', keywords: 'archive 归档 存档' },
  { name: 'Box', label: '收纳盒', category: 'organize', keywords: 'box 箱子 容器' },
  { name: 'Blocks', label: '积木块', category: 'organize', keywords: 'blocks 模块 组件 积木' },
  { name: 'Puzzle', label: '拼图块', category: 'organize', keywords: 'puzzle 扩展 插件' },
  { name: 'Tag', label: '标签', category: 'organize', keywords: 'tag 标签 分类' },

  // 数据目标
  { name: 'ChartColumn', label: '柱状图', category: 'chart', keywords: 'chart bar 统计 柱形 图表' },
  { name: 'LineChart', label: '折线图', category: 'chart', keywords: 'chart line 曲线 趋势 折线' },
  { name: 'PieChart', label: '饼图', category: 'chart', keywords: 'chart pie 饼图 占比' },
  { name: 'TrendingUp', label: '上升趋势', category: 'chart', keywords: 'up trend 增长 上升 进步' },
  { name: 'Target', label: '靶心', category: 'chart', keywords: 'target 目标 命中 瞄准' },
  { name: 'Crosshair', label: '准星', category: 'chart', keywords: 'crosshair 精确 瞄准' },
  { name: 'Flag', label: '旗帜', category: 'chart', keywords: 'flag 旗子 里程碑' },
  { name: 'Compass', label: '指南针', category: 'chart', keywords: 'compass 罗盘 方向 导航' },
  { name: 'Rocket', label: '火箭', category: 'chart', keywords: 'rocket 加速 冲刺 发射' },
  { name: 'Zap', label: '闪电', category: 'chart', keywords: 'zap 快 冲刺 能量 电' },
  { name: 'Flame', label: '火焰', category: 'chart', keywords: 'fire 热门 重点 燃 火' },
  { name: 'Timer', label: '计时器', category: 'chart', keywords: 'timer 倒计时 计时 秒表' },
  { name: 'Hourglass', label: '沙漏', category: 'chart', keywords: 'time 时间 等待' },
  { name: 'Calendar', label: '日历', category: 'chart', keywords: 'date 日期 日程 时间' },
  { name: 'CalendarCheck', label: '日历打卡', category: 'chart', keywords: 'check 打卡 计划 日程' },
  { name: 'Clock', label: '时钟', category: 'chart', keywords: 'time 时间 历史' },

  // 标记激励
  { name: 'Star', label: '星标', category: 'mark', keywords: 'star 星星 收藏 星' },
  { name: 'Bookmark', label: '书签', category: 'mark', keywords: 'bookmark 收藏 书签' },
  { name: 'Heart', label: '爱心', category: 'mark', keywords: 'love 喜欢 心' },
  { name: 'ThumbsUp', label: '点赞', category: 'mark', keywords: 'like 赞 好评' },
  { name: 'Pin', label: '图钉', category: 'mark', keywords: 'pin 置顶 固定 钉' },
  { name: 'Award', label: '奖章', category: 'mark', keywords: 'award 荣誉 奖励' },
  { name: 'Medal', label: '奖牌', category: 'mark', keywords: 'medal 名次 荣誉' },
  { name: 'Trophy', label: '奖杯', category: 'mark', keywords: 'trophy 冠军 奖杯' },
  { name: 'Check', label: '对勾', category: 'mark', keywords: 'ok 完成 正确 勾' },
  { name: 'CircleCheck', label: '圆圈对勾', category: 'mark', keywords: 'success 完成 成功 正确' },
  { name: 'SquareCheck', label: '方块对勾', category: 'mark', keywords: 'checkbox 勾选 完成' },
  { name: 'CircleX', label: '圆圈叉', category: 'mark', keywords: 'error 错误 关闭' },

  // 功能设置
  { name: 'Settings', label: '设置', category: 'func', keywords: 'gear 齿轮 配置' },
  { name: 'Palette', label: '调色盘', category: 'func', keywords: 'theme 颜色 主题 皮肤' },
  { name: 'Sparkles', label: '灵感闪光', category: 'func', keywords: 'ai magic 灵感 AI 亮点' },
  { name: 'Wand2', label: '魔法棒', category: 'func', keywords: 'magic 魔法 智能 生成' },
  { name: 'Users', label: '用户组', category: 'func', keywords: 'team 用户 团队 多人' },
  { name: 'User', label: '个人用户', category: 'func', keywords: 'user 用户 个人' },
  { name: 'Shield', label: '盾牌', category: 'func', keywords: 'shield 安全 防护' },
  { name: 'ShieldCheck', label: '安全盾', category: 'func', keywords: 'security 权限 验证 安全' },
  { name: 'Lock', label: '锁', category: 'func', keywords: 'password 密码 锁定' },
  { name: 'Unlock', label: '解锁', category: 'func', keywords: 'unlock 开放 解锁' },
  { name: 'KeyRound', label: '钥匙', category: 'func', keywords: 'key 密钥 密码 权限' },
  { name: 'MessageSquare', label: '对话气泡', category: 'func', keywords: 'chat 聊天 消息 对话' },
  { name: 'Bot', label: 'AI 机器人', category: 'func', keywords: 'ai robot 助手 机器人' },
  { name: 'Eye', label: '眼睛', category: 'func', keywords: 'view 查看 可见 预览' },
  { name: 'EyeOff', label: '隐藏眼睛', category: 'func', keywords: 'eye off 隐藏 不可见 关闭预览' },
  { name: 'Search', label: '搜索', category: 'func', keywords: 'find 查找 检索' },
  { name: 'Filter', label: '筛选器', category: 'func', keywords: 'filter 过滤 条件' },
  { name: 'Link2', label: '链接', category: 'func', keywords: 'url 超链接 关联' },
  { name: 'Paperclip', label: '回形针', category: 'func', keywords: 'attach 附件 夹' },
  { name: 'ImagePlus', label: '图片', category: 'func', keywords: 'img 图片 配图 插图' },
  { name: 'Camera', label: '相机', category: 'func', keywords: 'photo 拍照 截图' },
  { name: 'Bell', label: '铃铛', category: 'func', keywords: 'notify 通知 提醒' },

  // 通用操作
  { name: 'Home', label: '主页', category: 'action', keywords: 'house 首页 房子 家' },
  { name: 'Pencil', label: '铅笔编辑', category: 'action', keywords: 'edit 编辑 修改' },
  { name: 'SquarePen', label: '方框编辑', category: 'action', keywords: 'write 编辑 书写' },
  { name: 'Trash2', label: '垃圾桶', category: 'action', keywords: 'delete 删除 清除' },
  { name: 'Copy', label: '复制', category: 'action', keywords: 'copy 拷贝 副本' },
  { name: 'Plus', label: '加号', category: 'action', keywords: 'add 新增 添加' },
  { name: 'RefreshCw', label: '刷新同步', category: 'action', keywords: 'sync 刷新 更新 同步' },
  { name: 'RotateCcw', label: '重刷重练', category: 'action', keywords: 'redo 重刷 重做 错题 循环' },
  { name: 'Undo2', label: '撤销', category: 'action', keywords: 'undo 撤回 回退' },
  { name: 'Upload', label: '上传导入', category: 'action', keywords: 'import 上传 导入' },
  { name: 'Download', label: '下载导出', category: 'action', keywords: 'export 下载 导出' },
  { name: 'Save', label: '保存', category: 'action', keywords: 'save 存储 保存' },
  { name: 'Play', label: '播放开始', category: 'action', keywords: 'start 播放 开始' },
  { name: 'MoveRight', label: '向右箭头', category: 'action', keywords: 'arrow 前往 右箭头' },
  { name: 'MoreHorizontal', label: '更多', category: 'action', keywords: 'more 省略号 更多' },
]

export function findIconMeta(name?: string | null): IconCatalogItem | undefined {
  const n = String(name || '').trim()
  if (!n) return undefined
  return ICON_ITEMS.find(i => i.name === n) || ICON_ITEMS.find(i => i.name.toLowerCase() === n.toLowerCase())
}

/** 校验目录内图标全部真实存在且组件可解析（测试/构建前置自检用） */
export function listBrokenCatalogIcons(): string[] {
  return ICON_ITEMS.filter(i => !ICON_COMPONENTS[i.name]).map(i => i.name)
}
