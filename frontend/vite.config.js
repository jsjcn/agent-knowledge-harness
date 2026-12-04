import { defineConfig, loadEnv } from 'vite'
import vue from '@vitejs/plugin-vue'

export default defineConfig(({ mode }) => {
  const env = loadEnv(mode, '..', '')
  const backend = `http://127.0.0.1:${env.APP_PORT || 18085}`
  return {
    plugins: [vue()],
    server: { proxy: { '/api': backend, '/actuator': backend } },
  }
})
