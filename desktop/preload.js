const { contextBridge, ipcRenderer } = require('electron')

contextBridge.exposeInMainWorld('beyond', {
  savePhoto: data => ipcRenderer.invoke('save-photo', data),
  startVideo: extension => ipcRenderer.invoke('video-start', extension),
  videoData: data => ipcRenderer.invoke('video-data', data),
  endVideo: () => ipcRenderer.invoke('video-end'),
  openFolder: kind => ipcRenderer.invoke('open-folder', kind)
})
