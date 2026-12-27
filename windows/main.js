// Organizador para Windows: a mesma tela do app, com acesso direto à pasta sincronizada.
const { app, BrowserWindow, ipcMain, dialog, shell, Menu } = require('electron')
const fs = require('fs/promises')
const path = require('path')
const os = require('os')

let win = null
let root = ''
const cfgFile = () => path.join(app.getPath('userData'), 'pasta.json')
const isDir = async p => { try { return (await fs.stat(p)).isDirectory() } catch { return false } }

async function loadRoot () {
  try { root = JSON.parse(await fs.readFile(cfgFile(), 'utf8')).root || '' } catch { root = '' }
  if (!root) {
    const d = path.join(os.homedir(), 'Organizador')
    if (await isDir(d)) root = d
  }
}

/* só caminhos dentro da pasta escolhida */
function inside (rel) {
  const parts = String(rel).split('/')
  if (!root || !rel || parts.some(p => !p || p === '.' || p === '..' || p.includes('\\') || p.includes(':'))) throw new Error('Caminho inválido')
  return path.join(root, ...parts)
}

const skip = n => (n.startsWith('.') && n !== '.cofre.json' && n !== '.organizador-sync') || /^~\$|\.tmp$|^desktop\.ini$|^thumbs\.db$/i.test(n)

async function list () {
  const out = []
  // qualquer erro de leitura interrompe tudo: uma lista incompleta pareceria arquivos apagados
  async function walk (dir, prefix) {
    for (const e of await fs.readdir(dir, { withFileTypes: true })) {
      if (skip(e.name)) continue
      const full = path.join(dir, e.name); const rel = prefix + e.name
      if (e.isDirectory()) { out.push({ path: rel, dir: true, size: 0, mtime: 0 }); await walk(full, rel + '/') } else if (e.isFile()) {
        const s = await fs.stat(full)
        out.push({ path: rel, dir: false, size: s.size, mtime: Math.floor(s.mtimeMs) })
      }
    }
  }
  await walk(root, '')
  return out
}

const handlers = {
  ready: async () => !!root && await isDir(root),
  folder: async () => root,
  pick: async () => {
    const r = await dialog.showOpenDialog(win, { title: 'Escolha a pasta sincronizada', defaultPath: root || os.homedir(), properties: ['openDirectory'] })
    if (r.canceled || !r.filePaths[0]) return ''
    root = r.filePaths[0]
    await fs.writeFile(cfgFile(), JSON.stringify({ root }))
    return root
  },
  list,
  read: async rel => new Uint8Array(await fs.readFile(inside(rel))),
  write: async (rel, data) => {
    const out = inside(rel)
    await fs.mkdir(path.dirname(out), { recursive: true })
    const tmp = path.join(path.dirname(out), '.org-' + process.pid + '-' + Date.now() + '.tmp')
    await fs.writeFile(tmp, Buffer.from(data))
    try { await fs.rename(tmp, out) } catch { await fs.copyFile(tmp, out); await fs.rm(tmp, { force: true }) }
    const s = await fs.stat(out)
    return { size: s.size, mtime: Math.floor(s.mtimeMs) }
  },
  mkdir: async rel => { await fs.mkdir(inside(rel), { recursive: true }) },
  // apaga um arquivo ou uma pasta vazia; nunca uma pasta com conteúdo
  remove: async rel => {
    const p = inside(rel)
    try { if (await isDir(p)) { await fs.chmod(p, 0o777).catch(() => {}); await fs.rmdir(p) } else await fs.unlink(p) } catch {}
  }
}

/* só documentos e mídia abrem direto; programas e scripts nunca são executados */
const OPENABLE = /\.(pdf|docx?|xlsx?|pptx?|od[tsp]|rtf|txt|csv|md|png|jpe?g|gif|webp|bmp|heic|mp3|m4a|wav|ogg|opus|mp4|mov|mkv|avi|webm|3gp|zip)$/i
const openDir = () => path.join(app.getPath('temp'), 'organizador-aberto')
const cleanOpen = () => { try { require('fs').rmSync(openDir(), { recursive: true, force: true }) } catch {} }
const safeName = n => path.basename(String(n)).replace(/[<>:"/\\|?*\x00-\x1f]/g, '_').replace(/[. ]+$/, '') || 'arquivo'

handlers.save = async (name, data) => {
  const r = await dialog.showSaveDialog(win, { title: 'Salvar arquivo', defaultPath: path.join(app.getPath('downloads'), safeName(name)) })
  if (r.canceled || !r.filePath) return ''
  await fs.writeFile(r.filePath, Buffer.from(data))
  return r.filePath
}
handlers.open = async (name, data) => {
  const n = safeName(name)
  if (!OPENABLE.test(n)) return 'Este tipo de arquivo não abre direto. Use Baixar.'
  await fs.mkdir(openDir(), { recursive: true })
  const out = path.join(await fs.mkdtemp(path.join(openDir(), 'a-')), n)
  await fs.writeFile(out, Buffer.from(data))
  const err = await shell.openPath(out)
  return err ? 'Não há um programa no computador para abrir este arquivo.' : ''
}

const external = url => { if (/^(https?|mailto|tel):/i.test(url)) shell.openExternal(url) }

function createWindow () {
  win = new BrowserWindow({
    width: 1100,
    height: 760,
    title: 'Organizador',
    icon: path.join(__dirname, 'icon.png'),
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, sandbox: true, nodeIntegration: false }
  })
  win.webContents.setWindowOpenHandler(({ url }) => { external(url); return { action: 'deny' } })
  win.webContents.on('will-navigate', (e, url) => { e.preventDefault(); external(url) })
  win.loadFile(path.join(__dirname, 'index.html'))
}

if (!app.requestSingleInstanceLock()) app.quit()
else {
  app.on('second-instance', () => { if (win) { if (win.isMinimized()) win.restore(); win.focus() } })
  app.whenReady().then(async () => {
    Menu.setApplicationMenu(null)
    cleanOpen()
    await loadRoot()
    for (const [name, fn] of Object.entries(handlers)) ipcMain.handle('fs:' + name, (_e, ...args) => fn(...args))
    createWindow()
  })
  app.on('window-all-closed', () => app.quit())
  app.on('will-quit', cleanOpen)
}
