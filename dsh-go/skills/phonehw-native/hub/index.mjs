import { execFile } from 'node:child_process'
import { randomUUID } from 'node:crypto'
import { promisify } from 'node:util'

export const name = 'dsh-go-phonehw-hub'
const execute = promisify(execFile)
const pageSize = 10
const stack = (...children) => ({ type: 'stack', children: children.filter(Boolean) })
const text = value => ({ type: 'text', text: value })
const fields = (...items) => ({ type: 'keyValue', items: items.filter(Boolean) })
const buttons = (...items) => ({ type: 'actions', items: items.filter(Boolean) })
const label = (value, limit = 80) => Array.from(String(value).replace(/\s+/g, ' ')).slice(0, limit).join('')
const title = app => label(app.title || app.id, 32)
const reference = app => app && typeof app.id === 'string' && /^[a-z][a-z0-9.-]{0,63}$/.test(app.id) &&
  Number.isSafeInteger(app.revision) && app.revision >= 0 && !app.error
const valid = app => reference(app) && app.current
const damaged = app => app && typeof app.id === 'string' && /^[a-z][a-z0-9.-]{0,63}$/.test(app.id) && app.error === 'damaged_app'
const retained = app => reference(app) && app.retained === true && !app.current
const sections = { active: '我的应用', archived: '已归档', retained: '保留数据' }
const operations = { open: '打开', rollback: '回滚', uninstall: '卸载', clearData: '清除数据', gc: '清理旧版本' }
const formatBytes = bytes => {
  if (!Number.isFinite(bytes) || bytes <= 0) return '0 B'
  if (bytes < 1024) return bytes + ' B'
  const kb = bytes / 1024
  if (kb < 1024) return (kb < 10 ? kb.toFixed(1) : Math.round(kb)) + ' KB'
  const mb = kb / 1024
  if (mb < 1024) return (mb < 10 ? mb.toFixed(2) : mb.toFixed(1)) + ' MB'
  return (mb / 1024).toFixed(2) + ' GB'
}
const known = value => Number.isSafeInteger(value) && value >= 0
const sum = (list, select) => list.reduce((total, item) => {
  const value = select(item)
  return total + (known(value) ? value : 0)
}, 0)

function projectSummary({ projects, incomplete }) {
  const stale = projects.filter(p => p.staleLink).length
  return [
    text('Ubuntu 源码盘点 · ' + projects.length + ' 个工程 · ' +
      (incomplete ? '至少 ' : '') + formatBytes(sum(projects, p => p.bytes)) + (incomplete ? ' · 结果不完整' : '')),
    text('孤立工程 ' + projects.filter(p => p.orphaned).length +
      ' · 已注册独立入口 ' + projects.filter(p => p.registered).length + ' · 遗留链接 ' + stale),
    stale && text('旧插件已注销但链接仍在。请让 AI 核对后单独清理链接，再重新加载插件并检查对话＋。')]
}

const freedSuffix = bytes => (Number.isFinite(bytes) && bytes > 0 ? '，释放 ' + formatBytes(bytes) : '')

async function request(body, signal) {
  try {
    const { stdout } = await execute('/opt/phonehw/page',
      ['request', 'POST', '/v1/ui/open', '--input-json', JSON.stringify(body)], {
        env: { PATH: '/usr/bin:/bin', LD_LIBRARY_PATH: '/opt/phonehw', PHONEHW_TOKEN_FILE: '/.phonehw-page-token' },
        // Only reads and quick toggles are subject to the synchronous 3 s DSH limit.
        timeout: Object.hasOwn(operations, body.op) ? 5500 : 2650, signal, maxBuffer: 1024 * 1024,
      })
    return JSON.parse(stdout)
  } catch (error) {
    return { error: error.stderr?.match(/\b(revision_conflict|app_busy|activation_busy)\b/)?.[1] || 'offline' }
  }
}

function check(reply) {
  if (!reply || typeof reply !== 'object' || Array.isArray(reply) || Object.hasOwn(reply, 'error') || reply.ok === false || reply.success === false) throw new Error(reply?.error || 'offline')
  return reply
}

function message(error) {
  if (error.message === 'revision_conflict') return '工具版本或数据已变化，请重新选择'
  if (['app_busy', 'activation_busy'].includes(error.message)) return '工具正在使用，请关闭页面后再试'
  return '未确认操作结果，请刷新核对后再操作'
}

export function apply(ctx, { send = request, scan = async catalog => (await import('../scripts/library.mjs')).inventory(catalog) } = {}) {
  ctx.inject(['dshGo'], ({ dshGo }) => {
    const screens = new Map()
    const listeners = new Set()
    let timer, reading, catalogVersion = 0
    // Pending results cannot return a refresh effect. Notify the live panel instead.
    function refreshPanel(scope) {
      try {
        if (typeof dshGo.refresh !== 'function') return false
        dshGo.refresh('library', scope)
        return true
      } catch { return false } // A closed panel must not turn a successful write into a failure.
    }

    function returnToList(state) {
      state.id = null
      state.confirm = null
      catalogVersion++
      reading = undefined
      if (listeners.size) update()
    }

    function catalog() {
      // Multiple chat tabs share one in-flight read. Never cache a previous install.
      if (reading) return reading
      const version = catalogVersion
      reading = send({ op: 'list' }).then(check).then(({ apps, retained: saved = [] }) => {
        if (version !== catalogVersion) return catalog()
        if (!Array.isArray(apps)) throw new Error('offline')
        return {
          apps: apps.filter(valid),
          broken: apps.filter(damaged),
          saved: Array.isArray(saved) ? saved.filter(retained) : [],
        }
      }).finally(() => { if (version === catalogVersion) reading = undefined })
      return reading
    }

    async function update() {
      let status
      try {
        const { apps: all, broken } = await catalog()
        const busy = all.filter(a => a.busy)
        const active = all.filter(a => !a.archived)
        const errors = active.filter(a => a.lastError).length + broken.filter(a => !a.archived).length
        status = busy.length
          ? { text: '使用中 · ' + label(title(busy[0]), 12) + (busy.length > 1 ? ' 等' + busy.length + '项' : '') }
          : { text: '工具 ' + (active.length + broken.filter(a => !a.archived).length) + (errors ? ' · 有错误记录 ' + errors : '') }
      } catch { status = { text: '工具 · 未连接' } }
      for (const emit of listeners) emit(status)
    }

    dshGo.strip('status', (_scope, emit) => {
      listeners.add(emit)
      update()
      if (!timer) {
        timer = setInterval(update, 30000)
        timer.unref?.()
      }
      return () => {
        listeners.delete(emit)
        if (!listeners.size) {
          clearInterval(timer)
          timer = undefined
        }
      }
    })

    function screen(scope) {
      const key = scope.sessionId || ''
      if (!screens.has(key)) {
        if (screens.size >= 64) screens.delete(screens.keys().next().value)
        screens.set(key, { page: 0, section: 'active' })
      }
      return screens.get(key)
    }

    async function view(scope) {
      const state = screen(scope)
      // Only callbacks from this session's latest render can be invoked.
      const callbacks = state.callbacks = new Map()
      const confirmTokens = new Set()
      const bind = (fn, { confirm = false } = {}) => {
        const token = randomUUID()
        callbacks.set(token, fn)
        if (confirm) confirmTokens.add(token)
        return { id: 'tap', args: { token } }
      }
      const button = (label, fn, primary = false, opts) =>
        ({ label, action: bind(fn, opts), style: primary ? 'primary' : 'plain' })
      const go = changes => () => {
        Object.assign(state, { confirm: null, damaged: false }, changes)
        return { refresh: true }
      }
      const back = button('返回列表', go({ id: null, storage: false, inventory: null }))
      try {
        if (!state.id) {
          const { apps: all, broken, saved } = await catalog()
          const section = state.section
          const installed = [...all, ...broken]
          const entries = [...installed, ...saved]
          const storageIncomplete = entries.some(a => !known(a.storageBytes))
          const reclaimIncomplete = installed.some(a => !known(a.reclaimableBytes))
          const storage = sum(entries, a => known(a.storageBytes) ? a.storageBytes : a.dataBytes)
          const reclaim = sum(installed.filter(a => !a.busy), a => a.reclaimableBytes)
          const apps = (section === 'retained'
            ? saved
            : installed.filter(a => Boolean(a.archived) === (section === 'archived')))
            .sort((a, b) => title(a).localeCompare(title(b), 'zh') || a.id.localeCompare(b.id))
          const pages = Math.max(1, Math.ceil(apps.length / pageSize))
          const page = state.page = Math.min(state.page, pages - 1)
          const items = apps.slice(page * pageSize, (page + 1) * pageSize).map(app => ({
            title: title(app),
            subtitle: damaged(app)
              ? '清单损坏 · 请在桌面「我的应用」检查'
              : retained(app)
                ? '已卸载，保留本机数据' + (Number.isFinite(app.dataBytes) && app.dataBytes > 0 ? ' · ' + formatBytes(app.dataBytes) : '')
                : label(app.description || app.id),
            trailing: damaged(app) ? '异常' : retained(app) ? '管理' : label(app.current, 24),
            action: bind(go({ id: app.id, damaged: damaged(app) })),
          }))
          const used = (storageIncomplete ? '至少 ' : '') + formatBytes(storage)
          const free = (reclaimIncomplete ? '至少 ' : '') + formatBytes(reclaim)
          if (state.storage) return stack(
            text('存储管理'),
            fields(['Android 应用占用', used], ['可清理的历史文件', free], ['保留数据', saved.length + ' 项']),
            text('Ubuntu 源码和旧版独立 DSH 入口单独管理。'),
            ...(state.inventory ? projectSummary(state.inventory) : []),
            buttons(back, button('保留数据', go({ storage: false, inventory: null, section: 'retained', page: 0 })), button('刷新', go({}))),
            buttons(button('盘点 Ubuntu 源码', () => {
              let consumed = false
              return { pending: { label: '正在盘点 Ubuntu 源码', timeoutMs: 7000 }, result: async signal => {
                if (consumed) return { toast: '请刷新后重新选择' }
                consumed = true
                if (signal.aborted || callbacks !== state.callbacks || !callbacks.size || state.busy) return { toast: '请刷新后重新选择' }
                state.busy = true
                try {
                  const { apps, broken, saved } = await catalog()
                  const result = await scan({ apps: [...apps, ...broken], retained: saved })
                  if (signal.aborted || callbacks !== state.callbacks) return { toast: '盘点已取消' }
                  state.inventory = result
                  return { toast: refreshPanel(scope) ? '盘点完成' : '盘点完成，请刷新查看' }
                } catch { return { toast: '盘点未完成，请重试' } } finally { state.busy = false }
              } }
            }), state.inventory && button('让 AI 盘点', () => ({ insert: '请盘点 Ubuntu 源码工程、孤立工程与旧版独立 DSH 入口，说明占用及可清理项；先核对，再等待我的决定。' }))))
          const navigation = () => buttons(...Object.keys(sections).filter(key => key !== section)
              .map(key => button(sections[key], go({ section: key, page: 0 }))), button('存储管理', go({ storage: true })), button('刷新', go({})))
          if (section === 'active' && !entries.length) return stack(
            text('想做个什么工具？'),
            text('选一个示例填入对话，修改后再发送。也可以直接说你的想法。'),
            buttons(
              button('离线计数器', () => ({ insert: '帮我在手机上做个离线计数器，可以加一、撤销和清零。清零前让我确认，重新打开时记住上次的数字。' }), true),
              button('待办清单', () => ({ insert: '帮我做一个离线待办清单，可以添加、勾选和撤销，内容只保存在本机。' }))),
            navigation())

          return stack(
            text(sections[section] + ' · ' + apps.length + (pages > 1 ? '    第 ' + (page + 1) + '/' + pages + ' 页' : '')),
            text('Android 占用 · ' + used + '　可回收旧版本 ' + free),
            items.length ? { type: 'list', items } : text(section === 'active' ? '在对话里告诉 AI 想要什么工具。' : '暂无记录'),
            pages > 1 && buttons(page > 0 && button('上一页', go({ page: page - 1 })),
              page + 1 < pages && button('下一页', go({ page: page + 1 }))),
            navigation())
        }

        if (state.damaged) {
          const { broken } = await catalog()
          const record = broken.find(a => a.id === state.id)
          if (record) return stack(
            text(state.id + '  ·  状态异常'),
            { type: 'callout', tone: 'warn', text: record.damagedCurrent && Number.isSafeInteger(record.revision)
              ? '应用清单损坏。请在桌面「我的应用」中点「管理」尝试回滚，或选择卸载。'
              : '无法核实已安装版本。请在桌面「我的应用」中刷新检查，先保留本机数据。' },
            buttons(back, button('刷新', go({ damaged: true }))))
          if (callbacks === state.callbacks) state.damaged = false
        }

        const app = check(await send({ op: 'status', id: state.id }))
        const saved = state.section === 'retained'
        if (!(saved ? retained(app) : valid(app)) || app.id !== state.id)
          return stack(text('工具已变化，请返回列表核对'), buttons(back))
        const { id, current: version, revision: expectedRevision, previous } = app
        const target = { id, expectedRevision }
        const heading = text(saved ? '保留数据' : title(app) + '  ·  ' + version)
        const manage = typeof app.archived === 'boolean'
        // Older hosts permanently delete data on uninstall. Never use that endpoint without the new contract.
        const uninstall = !saved && !app.busy && app.retainsDataOnUninstall === true
        const rollback = previous && previous !== version && Object.hasOwn(app.versions ?? {}, previous)
        const reclaimable = !saved && !app.busy &&
          ((Number.isSafeInteger(app.reclaimableVersions) ? app.reclaimableVersions : 0) +
            (Number.isSafeInteger(app.reclaimableImports) ? app.reclaimableImports : 0))
        const ask = op => () => {
          state.confirm = { op, expectedRevision, version, previous, until: Date.now() + 60000 }
          return { refresh: true }
        }
        const change = async (body, signal) => {
          const result = check(await send({ ...body, ...target }, signal))
          if (signal?.aborted) throw new Error('aborted')
          if (['archive', 'uninstall', 'clearData', 'gc'].includes(body.op)) {
            if ((app.supportsClearDataOnUninstall === true || result.id !== undefined) && result.id !== id) throw new Error('unverified')
            if (body.op === 'gc' && (!Array.isArray(result.versions) || !Array.isArray(result.imports))) throw new Error('unverified')
            const increment = body.op === 'gc' && result.versions.length + result.imports.length === 0 ? 0 : 1
            if (!Number.isSafeInteger(result.revision) || result.revision !== expectedRevision + increment) throw new Error('unverified')
          }
          let toast
          if (body.op === 'archive' && result.archived === body.archived) toast = body.archived ? '已归档' : '已恢复'
          if (body.op === 'uninstall' && result.uninstalled === true && body.clearData === true && result.cleared === true && result.retained === false)
            toast = '已卸载并清除本机数据' + freedSuffix(result.freedBytes)
          if (body.op === 'uninstall' && result.uninstalled === true && body.clearData !== true && result.retained === true && (result.cleared === undefined || result.cleared === false))
            toast = '已卸载，数据已保留' + freedSuffix(result.freedBytes)
          if (body.op === 'clearData' && result.cleared === true && (result.retained === undefined || result.retained === false)) toast = '已清除本机数据' + freedSuffix(result.freedBytes)
          if (body.op === 'gc' && result.apply === true && Array.isArray(result.versions) && result.versions.every(v => typeof v === 'string') && Array.isArray(result.imports) && result.imports.every(v => typeof v === 'string')) {
            const removed = result.versions.length + result.imports.length
            toast = removed > 0 ? '已清理 ' + removed + ' 项' + freedSuffix(result.reclaimedBytes) : '没有可清理的旧版本'
          }
          if (body.op === 'rollback' && result.opened === true && result.version === previous) toast = '已回滚至 ' + label(previous, 24)
          if (body.op === 'open' && result.opened === true && result.version === version) return { toast: '已打开' }
          if (!toast) throw new Error('unverified')
          returnToList(state)
          return { refresh: true, toast }
        }
        const defer = (body, until = Infinity) => {
          let consumed = false
          return {
            pending: { label: '正在' + operations[body.op], timeoutMs: 7000 },
            result: async signal => {
              if (consumed) return { toast: '请刷新后重新选择' }
              consumed = true
              if (signal.aborted || Date.now() > until || state.busy || callbacks !== state.callbacks || !callbacks.size) return { toast: '请刷新后重新选择' }
              state.busy = true
              state.confirm = null
              try {
                const { toast, refresh } = await change(body, signal)
                if (refresh) refreshPanel(scope)
                return { toast }
              } catch (error) {
                if (body.op !== 'open') {
                  // Even a timeout may follow a committed deletion. Re-read, never replay.
                  returnToList(state)
                  refreshPanel(scope)
                }
                return { toast: message(error) }
              } finally { state.busy = false }
            },
          }
        }
        if (state.confirm) {
          const pending = state.confirm
          if (Date.now() > pending.until || pending.expectedRevision !== expectedRevision || pending.version !== version || pending.previous !== previous)
            return stack(text('工具已变化，请重新核对'), buttons(back))
          const op = pending.op
          const choice = {
            uninstall: uninstall && {
              body: { op, version, confirm: id },
              wipeBody: app.supportsClearDataOnUninstall === true && { op, version, confirm: id, clearData: true },
              warning: '卸载后保留本机数据、文档和导入文件。同 ID 重装后可继续使用。',
            },
            clearData: saved && { body: { op, confirm: id }, warning: '将永久删除该工具保留的本机数据和导入文件，无法撤销。Ubuntu 源码不受影响。' },
            gc: reclaimable > 0 && {
              body: { op: 'gc', apply: true },
              warning: '将清理不再使用的 ' + reclaimable + ' 项历史版本/导入快照' +
                (Number.isFinite(app.reclaimableBytes) && app.reclaimableBytes > 0 ? '（约 ' + formatBytes(app.reclaimableBytes) + '）' : '') +
                '，保留当前版本、上一回滚版本与用户数据。',
            },
            rollback: rollback && { body: { op, version: previous }, warning: '将试启动 ' + previous + '，保留数据。成功后需要重新授权动作。' },
          }[op]
          if (!choice) return stack(text('当前状态不支持此操作'), buttons(back))
          const confirmTap = body => () => {
            if (Date.now() > pending.until) return go({})()
            // Revoke all confirm buttons on this screen (e.g. both 确认卸载 and 卸载并清数据) synchronously.
            for (const token of confirmTokens) callbacks.delete(token)
            state.confirm = null
            return defer(body, pending.until)
          }
          const removing = op === 'uninstall'
          return stack(heading, text(id),
            removing && fields(['移除', '已发布版本、授权和诊断'], ['桌面图标', '请求禁用'], ['不受影响', 'Ubuntu 源码、独立 DSH 插件']),
            removing ? text(choice.warning) : { type: 'callout', tone: 'warn', text: choice.warning },
            buttons(button('取消', go({})), button('确认' + operations[op], confirmTap(choice.body), removing, { confirm: true })),
            choice.wipeBody && { type: 'callout', tone: 'warn', text: '同时清除数据会永久删除本机数据、文档及导入文件，无法撤销。' },
            buttons(button('刷新', go({})), choice.wipeBody && button('卸载并清数据', confirmTap(choice.wipeBody), false, { confirm: true })))
        }
        if (saved) return stack(heading, text(id),
          Number.isFinite(app.dataBytes) && app.dataBytes > 0 && text('保留数据占用 · ' + formatBytes(app.dataBytes)),
          text('同一工具重新安装后可继续使用保留的数据。'),
          buttons(back, button('清除数据', ask('clearData'))))
        const prompt = intent => () => ({ insert: (intent === 'edit' ? '请修改这个应用' : '请使用这个应用回答问题，不修改代码') +
          '（' + id + '，版本 ' + version + '，修订 ' + expectedRevision + '）。先核对 agent help 和当前版本。我的需求是 ' })
        const ops = Array.isArray(app.aiOps) ? app.aiOps : []
        return stack(heading, app.description && text(label(app.description, 256)),
          fields(['应用 ID', id], known(app.storageBytes) && ['本机占用', formatBytes(app.storageBytes)],
            known(app.dataBytes) && ['应用数据', formatBytes(app.dataBytes)],
            known(app.codeBytes) && ['程序', formatBytes(app.codeBytes)]),
          app.busy && text('使用中，关闭工具后才能卸载。'),
          ops.length && text('已声明动作 · ' + label(ops.join('、'), 180)),
          (app.lastError || app.errors?.length) && text('存在历史错误记录，可让 AI 检查诊断日志。'),
          buttons(button('打开', () => defer({ op: 'open' }), true), button('问 AI', prompt('ask')), button('让 AI 修改', prompt('edit'))),
          (manage || rollback || reclaimable > 0) && buttons(
            manage && button(app.archived ? '恢复' : '归档', () => change({ op: 'archive', archived: !app.archived })),
            rollback && button('回滚', ask('rollback')), reclaimable > 0 && button('清理旧版本', ask('gc'))),
          buttons(back, button('刷新', go({})), uninstall && button('卸载', ask('uninstall'))))
      } catch {
        return stack(text('暂时无法读取工具，请检查 PhoneHW 会话。'), buttons(back, button('重试', go({}))))
      }
    }

    async function tap(scope, event) {
      const state = screen(scope)
      if (state.busy) return { toast: '正在处理，请稍候' }
      const fn = state.callbacks?.get(event.value?.token)
      if (!fn) return { refresh: true, toast: '列表已变化，请重新选择' }
      state.busy = true
      try {
        const effect = await fn()
        if (effect.refresh) state.callbacks.clear()
        // Consume once before handing work off to DSH, even if the user cancels or the response is lost.
        if (effect.pending) state.callbacks.delete(event.value.token)
        return effect
      } catch (error) {
        state.confirm = null
        state.callbacks.clear()
        return { refresh: true, toast: message(error) }
      } finally { state.busy = false }
    }
    // A data provider opts into the bridge's live stream; emit immediately to avoid its first-data wait.
    dshGo.panel('library', { view, data: (_scope, emit) => { emit({}) }, actions: { tap } })
  })
}
