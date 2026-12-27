import { build } from '../client/node_modules/vite/dist/node/index.js'
import vue from '../client/node_modules/@vitejs/plugin-vue/dist/index.mjs'
import { fileURLToPath } from 'node:url'
import path from 'node:path'

const local = path.dirname(fileURLToPath(import.meta.url))
const root = path.resolve(local, '../client')

const adapt = {
  name: 'offline-desktop',
  enforce: 'pre',
  transform(code, id) {
    if (id.endsWith('/src/App.vue')) {
      return code
        .replace(
          /  const savedUser = [\s\S]*?\n  fetchList\(\)\n\}\)/,
          "  currentUser.value = { id: 1, nickname: '本地单机版' }\n  fetchList()\n})",
        )
        .replace(/<button class="logout-btn"[\s\S]*?<\/button>/, '')
    }
    if (id.endsWith('/src/api.js')) {
      return code.replaceAll('localStorage.getItem(TOKEN_KEY)', 'null')
    }
  },
}

await build({
  root,
  configFile: false,
  envFile: false,
  envDir: false,
  plugins: [adapt, vue()],
  build: { outDir: path.join(local, 'web'), emptyOutDir: true },
})
