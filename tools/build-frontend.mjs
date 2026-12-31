// 前端统一构建入口：把 TEMP/TMP 指向工作区运行数据目录，避免 esbuild 在系统临时目录
// 清理文件时被安全软件拦截（表现为 "Access is denied" 导致构建中断）。
import { spawnSync } from 'node:child_process'
import { mkdirSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const toolsDir = dirname(fileURLToPath(import.meta.url))
const studioRoot = resolve(toolsDir, '..')
const frontendDir = resolve(studioRoot, 'frontend')
const tmpDir = resolve(studioRoot, '..', '运行数据', 'kaoyan-studio', 'tmp-fe')

mkdirSync(tmpDir, { recursive: true })
const env = { ...process.env, TEMP: tmpDir, TMP: tmpDir }

function run(args) {
  const r = spawnSync('npx', args, { cwd: frontendDir, env, stdio: 'inherit', shell: true })
  if (r.status !== 0) process.exit(r.status ?? 1)
}

run(['vue-tsc', '--noEmit'])
run(['vite', 'build'])
