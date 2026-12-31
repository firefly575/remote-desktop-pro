'use strict';
// 预加载脚本：向渲染进程暴露最小 API（连接设置 / 远程开机用）
const { contextBridge, ipcRenderer } = require('electron');

contextBridge.exposeInMainWorld('cloudplay', {
  getConfig: () => ipcRenderer.invoke('get-config'),
  saveUrl: (url) => ipcRenderer.invoke('save-url', url),
  // 无法连接服务器页：自动 / 内网直连（扫描同内网服务器）/ 公网连接（手填公网地址）
  saveConnection: (payload) => ipcRenderer.invoke('save-connection', payload),
  scanLan: () => ipcRenderer.invoke('scan-lan'),
  testServer: (payload) => ipcRenderer.invoke('test-server', payload),
  openExternal: (url) => ipcRenderer.invoke('open-external', url),
  // 远程开机（Wake-on-LAN）：保存主机网卡信息 / 从本机发送 Magic Packet / 重新连接主机
  saveWolConfig: (mac, broadcast, port, extra) => ipcRenderer.invoke('save-wol', mac, broadcast, port, extra),
  wakeHost: () => ipcRenderer.invoke('wake-host'),
  reconnect: () => ipcRenderer.invoke('reconnect'),
});
