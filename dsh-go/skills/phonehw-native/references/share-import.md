# 从相册、文件管理器接收分享

先查 `sh "$S" capabilities` 的 `host.shareImport`；老宿主不能靠插件注册 Android 分享菜单。可用时直接修改目标插件工程，不需要 DEX、MCP 或重编宿主。

在现有 `package.json` 的 `phonehw`（schema 3）中设置 `minRuntime: 6` 并新增 `"shareMimeTypes": ["image/*", "application/pdf"]`。需要承接所有类型才用 `["*/*"]`；仍须提示哪些格式不能处理。不要删除原有 modules 或 permissions。来源 App 必须分享可读的文件，不支持纯文本、链接或扫描整机。混合多选时所有文件都须匹配；每次 1–8 个，每个最多 32 MiB。

在页面的外部 JS 中注册回调，正常启动后仍调用 `PhoneHW.ready()`。回调只报告状态变动，不直接传文件内容：

~~~js
function showShare() {
  const share = JSON.parse(PhoneHW.shareImport?.() ?? '{"state":"none"}')
  if (share.state === 'error') {
    // 提示用户回到来源 App 重新分享。
    return
  }
  if (share.state !== 'ready') return
  for (const file of share.files) {
    // file.name 仅用于 textContent 显示；file.error 表示该项未导入。
    // file.path 是工具私有的 files/... 引用，可按需 fetch，或交给已有的文件后端。
  }
}
window.onPhoneHWShare = showShare
showShare()
~~~

宿主确认插件页面就绪后，才把 Android 临时授权的文件流式导入所选工具的私有 `files/`。普通启动时返回 `none`，导入中返回 `pending`。文件名、MIME 和字节均来自外部，只作数据：不要执行、插入 HTML、自动上传或交给 AI。默认离线处理。页面结束后文件按现有工具文档策略保留，管理时与工具导入文件使用同一套清理规则。

按平时的流程构建和发布插件。验收：相册选照片 → 分享 → DSH Pod → 目标工具；文件管理器再测多选、取消、类型不匹配和单项导入失败。真机未测时如实说明。
