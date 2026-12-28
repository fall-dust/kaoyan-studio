export interface ProviderModelItem {
  id: string
  vision?: boolean
}

export interface ProviderPreset {
  key: string
  name: string
  group: string
  baseUrl: string
  defaultModel: string
  models: ProviderModelItem[]
  keyUrl: string
  docsHint: string
}

/**
 * 常见 OpenAI 兼容服务商预设模板（仅作表单预填与推荐，不存任何密钥）。
 * 后端在 Base URL 后自动拼接 /chat/completions，因此模板统一给到接口版本前缀（如 /v1、/v4、/compatible-mode/v1），不带 /chat/completions。
 */
export const AI_PROVIDER_PRESETS: ProviderPreset[] = [
  {
    key: 'deepseek',
    name: 'DeepSeek 官方',
    group: '国内主流（直连）',
    baseUrl: 'https://api.deepseek.com',
    defaultModel: 'deepseek-flash',
    models: [
      { id: 'deepseek-flash' },
      { id: 'deepseek-v4-pro' },
      { id: 'deepseek-chat' },
      { id: 'deepseek-reasoner' },
    ],
    keyUrl: 'https://platform.deepseek.com/api_keys',
    docsHint: '点右侧链接进入 DeepSeek 开放平台「API keys」创建 sk- 开头的密钥。默认 deepseek-flash；模型迭代快，填 Key 后点「拉取可用模型」可同步你账号真实型号。官方多为纯文本模型，看图判题请选视觉模型。',
  },
  {
    key: 'kimi',
    name: '月之暗面 Kimi',
    group: '国内主流（直连）',
    baseUrl: 'https://api.moonshot.cn/v1',
    defaultModel: 'kimi-latest',
    models: [
      { id: 'kimi-latest', vision: true },
      { id: 'kimi-k2-0905-preview' },
      { id: 'moonshot-v1-8k' },
      { id: 'moonshot-v1-32k' },
      { id: 'moonshot-v1-128k' },
    ],
    keyUrl: 'https://platform.moonshot.cn/console/api-keys',
    docsHint: '在 Moonshot 开放平台「API Key 管理」创建密钥（sk- 开头）；默认 kimi-latest 支持直接看图读题。',
  },
  {
    key: 'qwen',
    name: '通义千问（阿里云百炼）',
    group: '国内主流（直连）',
    baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    defaultModel: 'qwen-vl-max',
    models: [
      { id: 'qwen-vl-max', vision: true },
      { id: 'qwen-vl-plus', vision: true },
      { id: 'qwen-plus' },
      { id: 'qwen-max' },
    ],
    keyUrl: 'https://bailian.console.aliyun.com/',
    docsHint: '在阿里云百炼控制台开通服务后创建 API-KEY（sk- 开头）。默认 qwen-vl-max 支持直接看图读题，也可换更经济的纯文本 qwen-plus。',
  },
  {
    key: 'glm',
    name: '智谱 AI（GLM）',
    group: '国内主流（直连）',
    baseUrl: 'https://open.bigmodel.cn/api/paas/v4',
    defaultModel: 'glm-4-flash',
    models: [
      { id: 'glm-4-flash' },
      { id: 'glm-4-plus' },
      { id: 'glm-4.1v-thinking-flash', vision: true },
      { id: 'glm-4v-plus-0111', vision: true },
    ],
    keyUrl: 'https://open.bigmodel.cn/usercenter/apikeys',
    docsHint: '在智谱开放平台创建 API Key；glm-4-flash 为轻量免费文本模型，如需看图读题可点「拉取可用模型」选带 4v / v 的视觉模型。',
  },
  {
    key: 'ark',
    name: '火山方舟（豆包 Doubao）',
    group: '国内主流（直连）',
    baseUrl: 'https://ark.cn-beijing.volces.com/api/v3',
    defaultModel: 'deepseek-v4-1-flash-260910',
    models: [
      { id: 'deepseek-v4-1-flash-260910', vision: true },
      { id: 'doubao-seed-2-1-lite-260915', vision: true },
      { id: 'doubao-seed-2-1-turbo-260628', vision: true },
      { id: 'doubao-seed-2-1-pro-260628', vision: true },
      { id: 'deepseek-v4-pro-ga-260813', vision: false },
    ],
    keyUrl: 'https://console.volcengine.com/ark',
    docsHint: '已预填常用对话型号，也可点「拉取可用模型」只查看对话型号（已自动隐藏向量/绘图模型），或粘贴控制台已开通的 ep- 接入点 ID。',
  },
  {
    key: 'hunyuan',
    name: '腾讯混元',
    group: '国内主流（直连）',
    baseUrl: 'https://api.hunyuan.cloud.tencent.com/v1',
    defaultModel: 'hunyuan-turbos-latest',
    models: [
      { id: 'hunyuan-turbos-latest' },
      { id: 'hunyuan-vision', vision: true },
      { id: 'hunyuan-lite' },
    ],
    keyUrl: 'https://console.cloud.tencent.com/hunyuan/api-key',
    docsHint: '在腾讯云控制台开通混元大模型并创建 API Key；需看图读题可选 hunyuan-vision 或点「拉取可用模型」挑选视觉型号。',
  },
  {
    key: 'siliconflow',
    name: '硅基流动 SiliconFlow（聚合）',
    group: '聚合平台与海外',
    baseUrl: 'https://api.siliconflow.cn/v1',
    defaultModel: 'Qwen/Qwen2.5-VL-72B-Instruct',
    models: [
      { id: 'Qwen/Qwen2.5-VL-72B-Instruct', vision: true },
      { id: 'deepseek-ai/DeepSeek-V3' },
      { id: 'Qwen/Qwen2.5-7B-Instruct' },
    ],
    keyUrl: 'https://cloud.siliconflow.cn/account/ak',
    docsHint: '聚合平台一个 Key 可用多家开源模型；模型名较多，强烈建议填好 Key 后点「拉取可用模型」从列表里直接挑。',
  },
  {
    key: 'openrouter',
    name: 'OpenRouter（聚合海外）',
    group: '聚合平台与海外',
    baseUrl: 'https://openrouter.ai/api/v1',
    defaultModel: 'openai/gpt-4o-mini',
    models: [
      { id: 'openai/gpt-4o-mini', vision: true },
      { id: 'google/gemini-2.5-flash', vision: true },
      { id: 'anthropic/claude-sonnet-4', vision: true },
      { id: 'deepseek/deepseek-chat' },
    ],
    keyUrl: 'https://openrouter.ai/keys',
    docsHint: '一个 Key 调用 GPT / Claude / Gemini / DeepSeek 等模型，点「拉取可用模型」可获取全部型号（访问海外网络需自备网络条件）。',
  },
  {
    key: 'openai',
    name: 'OpenAI 官方',
    group: '聚合平台与海外',
    baseUrl: 'https://api.openai.com/v1',
    defaultModel: 'gpt-4o-mini',
    models: [
      { id: 'gpt-4o-mini', vision: true },
      { id: 'gpt-4o', vision: true },
      { id: 'gpt-4.1-mini', vision: true },
    ],
    keyUrl: 'https://platform.openai.com/api-keys',
    docsHint: '在 OpenAI 平台创建 API Key；以上型号均支持看图读题（国内直连需自备网络访问条件）。',
  },
  {
    key: 'ollama',
    name: 'Ollama 本地模型（免真实密钥）',
    group: '本地与自定义',
    baseUrl: 'http://127.0.0.1:11434/v1',
    defaultModel: '',
    models: [],
    keyUrl: '',
    docsHint: '本机运行 Ollama 并下载模型后，直接点「拉取可用模型」自动列出本地已装模型；API Key 已预填 ollama 占位即可。',
  },
  {
    key: 'custom',
    name: '自定义 OpenAI 兼容接口',
    group: '本地与自定义',
    baseUrl: '',
    defaultModel: '',
    models: [],
    keyUrl: '',
    docsHint: '支持任何兼容 OpenAI 格式的平台：Base URL 填到接口前缀即可（如 https://xxx.com/v1），无需自己拼 /chat/completions 后缀。',
  },
]

/** 非对话模型名称特征：向量嵌入、重排、绘图、视频、语音、3D 等不支持 /chat/completions 的模型 */
export function isNonChatModelId(modelId: string): boolean {
  const low = String(modelId || '').toLowerCase()
  return /embedding|bge[-_/]|rerank|text-embedding|dall-e|flux[-_.]|stable-diffusion|sdxl|seedream|seedance|seed3d|hitem3d|hyper3d|tts[-_]|whisper|cosyvoice|sensevoice|paraformer|moderation|text-to-image|image-generation|video-generation/.test(low)
}

/** 未在预设中显式标注的模型（如从接口拉回来的新模型），按常见命名规则推测是否支持看图 */
export function guessModelVision(modelId: string, preset?: ProviderPreset | null): boolean {
  const id = String(modelId || '').trim()
  if (!id || isNonChatModelId(id)) return false
  const hit = preset?.models.find(m => m.id === id)
  if (hit && hit.vision !== undefined) return !!hit.vision
  const low = id.toLowerCase()
  return /vision|vl[-_.]|qwen-vl|glm-4v|glm-4\.1v|claude-|gpt-4o|gpt-4\.1|gemini-|hunyuan-vision|kimi-latest|pixtral|llava/.test(low)
}
