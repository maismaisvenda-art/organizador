// Organizador para Windows: a mesma tela do app, com acesso direto à pasta sincronizada.
const { app, BrowserWindow, ipcMain, dialog, shell, Menu, safeStorage } = require('electron')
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

const lixo = n => /^~\$|^desktop\.ini$|^thumbs\.db$/i.test(n)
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
    try { if (await isDir(p)) {
        // temporários do Windows e do Word não são documentos: não podem segurar uma pasta apagada
        const dentro = await fs.readdir(p, { withFileTypes: true })
        if (dentro.every(e => e.isFile() && lixo(e.name))) for (const e of dentro) await fs.unlink(path.join(p, e.name)).catch(() => {})
        await fs.chmod(p, 0o777).catch(() => {}); await fs.rmdir(p)
      } else await fs.unlink(p) } catch {}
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

/* ---------- Google Drive: entrar pelo navegador e guardar o acesso protegido pelo Windows ---------- */
const crypto = require('crypto')
const http = require('http')
const gFile = () => path.join(app.getPath('userData'), 'google.bin')
let gCfg = null; let gTok = null
async function gLoad () {
  if (gCfg) return gCfg
  try { gCfg = JSON.parse(safeStorage.decryptString(await fs.readFile(gFile()))) } catch { gCfg = {} }
  return gCfg
}
const gSave = async () => fs.writeFile(gFile(), safeStorage.encryptString(JSON.stringify(gCfg)))
async function gPost (params) {
  const r = await fetch('https://oauth2.googleapis.com/token', { method: 'POST', body: new URLSearchParams(params) })
  const j = await r.json()
  if (!r.ok) throw Object.assign(new Error('Google: ' + (j.error_description || j.error || r.status)), { code: j.error })
  return j
}
async function gLogin () {
  const state = crypto.randomBytes(16).toString('hex'); const verifier = crypto.randomBytes(48).toString('base64url')
  let done
  const codigo = new Promise((resolve, reject) => { done = { resolve, reject } })
  const server = http.createServer((req, res) => {
    const u = new URL(req.url, 'http://127.0.0.1')
    if (u.searchParams.get('state') !== state) { res.writeHead(404); return res.end() }
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8' })
    res.end('<h2>Pronto. Pode fechar esta aba e voltar ao Organizador.</h2>')
    u.searchParams.get('code') ? done.resolve(u.searchParams.get('code')) : done.reject(new Error('Acesso não autorizado no Google'))
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  const redirect = 'http://127.0.0.1:' + server.address().port
  const t = setTimeout(() => done.reject(new Error('Tempo esgotado esperando o Google')), 180000)
  try {
    await shell.openExternal('https://accounts.google.com/o/oauth2/v2/auth?' + new URLSearchParams({
      client_id: gCfg.id, redirect_uri: redirect, response_type: 'code', scope: 'https://www.googleapis.com/auth/drive.appdata', state,
      code_challenge: crypto.createHash('sha256').update(verifier).digest('base64url'), code_challenge_method: 'S256', access_type: 'offline', prompt: 'consent select_account' }))
    const code = await codigo
    const j = await gPost({ client_id: gCfg.id, client_secret: gCfg.secret, code, code_verifier: verifier, grant_type: 'authorization_code', redirect_uri: redirect })
    gCfg.refresh = j.refresh_token; await gSave()
    gTok = { v: j.access_token, ate: Date.now() + (j.expires_in - 60) * 1000 }
  } finally { clearTimeout(t); server.close() }
}
async function gToken (interativo, renovar) {
  await gLoad()
  if (renovar) gTok = null
  if (!gCfg.id) {
    if (!interativo) throw new Error('Entre no Google pela tela Sincronização')
    const r = await dialog.showOpenDialog(win, { title: 'Escolha o arquivo JSON que você baixou do Google', defaultPath: app.getPath('downloads'), filters: [{ name: 'JSON', extensions: ['json'] }], properties: ['openFile'] })
    if (r.canceled || !r.filePaths[0]) throw new Error('Nenhum arquivo escolhido')
    const j = JSON.parse(await fs.readFile(r.filePaths[0], 'utf8')).installed
    if (!j || !j.client_id || !j.client_secret) throw new Error('Este não é o JSON do "App para computador"')
    gCfg = { id: j.client_id, secret: j.client_secret }; await gSave()
  }
  if (gTok && gTok.ate > Date.now()) return gTok.v
  if (gCfg.refresh) {
    try {
      const j = await gPost({ client_id: gCfg.id, client_secret: gCfg.secret, refresh_token: gCfg.refresh, grant_type: 'refresh_token' })
      gTok = { v: j.access_token, ate: Date.now() + (j.expires_in - 60) * 1000 }
      return gTok.v
    } catch (e) { if (e.code !== 'invalid_grant') throw e; gCfg.refresh = ''; await gSave() }
  }
  if (!interativo) throw new Error('O Google pede para entrar de novo (tela Sincronização)')
  await gLogin()
  return gTok.v
}
handlers.driveToken = async (interativo, renovar) => { try { return { token: await gToken(interativo, renovar) } } catch (e) { return { erro: e.message } } }
/* os pedidos ao Drive saem por aqui; só para os endereços do Drive */
handlers.driveHttp = async (method, url, headers, body) => {
  if (!String(url).startsWith('https://www.googleapis.com/')) throw new Error('Endereço não permitido')
  const r = await fetch(url, { method, headers, body: body ? (typeof body === 'string' ? body : Buffer.from(body)) : undefined })
  return { status: r.status, location: r.headers.get('location'), body: new Uint8Array(await r.arrayBuffer()) }
}

/* ---------- pasta de entrada: o que for salvo nela entra sozinho no Organizador ---------- */
const inboxDir = () => path.join(app.getPath('downloads'), 'Para o Organizador')
const inboxFile = name => {
  if (!name || path.basename(name) !== name) throw new Error('Nome inválido')
  return path.join(inboxDir(), name)
}
handlers.inboxList = async () => {
  await fs.mkdir(inboxDir(), { recursive: true })
  const out = []
  for (const e of await fs.readdir(inboxDir(), { withFileTypes: true })) {
    if (!e.isFile() || /^[.~]|^desktop\.ini$|^thumbs\.db$|\.(crdownload|tmp|part|partial)$/i.test(e.name)) continue
    const s = await fs.stat(inboxFile(e.name)).catch(() => null)
    if (s && s.size && Date.now() - s.mtimeMs > 3000) out.push({ name: e.name, size: s.size })
  }
  return out
}
handlers.inboxRead = async name => new Uint8Array(await fs.readFile(inboxFile(name)))
handlers.inboxDone = async name => shell.trashItem(inboxFile(name))
handlers.inboxOpen = async () => { await fs.mkdir(inboxDir(), { recursive: true }); await shell.openPath(inboxDir()) }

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
