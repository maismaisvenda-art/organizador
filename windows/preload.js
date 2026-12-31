const { contextBridge, ipcRenderer } = require('electron')
const call = name => (...args) => ipcRenderer.invoke('fs:' + name, ...args)
contextBridge.exposeInMainWorld('__fsAdapter', {
  ready: call('ready'), list: call('list'), read: call('read'), write: call('write'), mkdir: call('mkdir'), remove: call('remove')
})
contextBridge.exposeInMainWorld('__desktop', { folder: call('folder'), pick: call('pick'), save: call('save'), open: call('open'), driveToken: call('driveToken'), driveHttp: call('driveHttp'), inboxList: call('inboxList'), inboxRead: call('inboxRead'), inboxDone: call('inboxDone'), inboxOpen: call('inboxOpen') })
