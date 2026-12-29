import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'
import { fileURLToPath, URL } from 'node:url'

const apiTarget = (globalThis as any).process?.env?.KAOYAN_API_TARGET || 'http://127.0.0.1:8788'
const proxy = {
  '/api': { target: apiTarget, changeOrigin: true },
  '/uploads': { target: apiTarget, changeOrigin: true },
  '/reports': { target: apiTarget, changeOrigin: true },
}

export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    host: '127.0.0.1',
    port: 5188,
    proxy,
  },
  preview: {
    host: '127.0.0.1',
    port: 5180,
    strictPort: true,
    proxy,
  },
  build: {
    outDir: 'dist',
    chunkSizeWarningLimit: 2000,
  },
})
