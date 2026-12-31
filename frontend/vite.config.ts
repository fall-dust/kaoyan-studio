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
    rollupOptions: {
      output: {
        // 大依赖单独分包：主包只留业务代码，避免首屏被 echarts/编辑器整包拖慢
        manualChunks(id: string) {
          if (!id.includes('node_modules')) return
          if (id.includes('echarts') || id.includes('zrender')) return 'vendor-echarts'
          if (id.includes('md-editor-v3') || id.includes('markdown-it') || id.includes('katex') || id.includes('dompurify')) return 'vendor-markdown'
          if (id.includes('codemirror') || id.includes('@lezer') || id.includes('crelt') || id.includes('w3c-keyname')) return 'vendor-editor'
          if (id.includes('@lucide')) return 'vendor-icons'
          if (id.includes('naive-ui') || id.includes('vueuc') || id.includes('seemly') || id.includes('css-render') || id.includes('treemate') || id.includes('vdirs') || id.includes('vooks') || id.includes('evtd') || id.includes('date-fns')) return 'vendor-naive'
          if (id.includes('/vue/') || id.includes('vue-router') || id.includes('pinia') || id.includes('@vue/')) return 'vendor-vue'
          return 'vendor'
        },
      },
    },
  },
})
