import { resolve } from 'node:path'
import { randomUUID } from 'node:crypto'
import { fileURLToPath } from 'node:url'
import { requestPage } from './release.mjs'

const appId = /^[a-z][a-z0-9.-]{0,63}$/
const actionId = /^[a-z][a-z0-9-]{0,31}$/
const failed = error => ({ status: 'failed', error })
const launch = id => ({ mode: 'ui', id })
const confirm = id => ({ status: 'needs_confirm', error: 'action_denied', presentation: launch(id) })

// Keep the first lookup cheap. Only a selected app needs a status request.
function catalog(apps, query, archived) {
  const terms = query.toLowerCase().trim().split(/\s+/)
  return apps.filter(app => app && Boolean(app.archived) === archived && appId.test(app.id) && app.current && !app.error)
    .map(({ id, title, description, current, aiOps }) => ({
      id, title: title || id, description: description || '', current,
      ...(aiOps?.length ? { actions: aiOps } : {}),
    }))
    .filter(app => terms.every(term => [app.id, app.title, app.description, ...(app.actions || [])].some(s => s.toLowerCase().includes(term))))
}

const validRevision = n => Number.isSafeInteger(n) && n >= 0
const validRoute = (info, route) => route && typeof route.kind === 'string' &&
  Object.hasOwn(info.agent?.routes ?? {}, route.kind) && Buffer.byteLength(JSON.stringify(route)) <= 2048

function handoff(info, route) {
  if (!validRevision(info.revision) || !validRoute(info, route)) return null
  return { id: info.id, version: info.current, expectedRevision: info.revision, route }
}

function verified(info, reply) {
  return reply.id === info.id && reply.version === info.current && reply.revision === info.revision
}

export async function agent(argv, transport = requestPage) {
  let pin
  let requestId
  const validKey = key => typeof key === 'string' && /^[a-zA-Z0-9_-]{8,80}$/.test(key)
  if (argv[0] === '--request-id') {
    requestId = argv[1]
    if (!validKey(requestId)) return failed('invalid_request_id')
    argv = argv.slice(2)
  }
  let expectedStateVersion
  if (argv[0] === '--state') {
    if (!/^\d+$/.test(argv[1]) || !validRevision(Number(argv[1])) || argv[2] !== '--at')
      return failed('invalid_state_version')
    expectedStateVersion = Number(argv[1])
    argv = argv.slice(2)
  }
  if (argv[0] === '--at') {
    const [, version, revision, command] = argv
    if (!version || !/^\d+$/.test(revision) || !validRevision(Number(revision)) ||
        !['context', 'run'].includes(command)) return failed('invalid_reference')
    pin = { version, revision: Number(revision) }
    argv = argv.slice(3)
  }
  const [op, id, action, input = ''] = argv
  if (expectedStateVersion !== undefined && op !== 'run') return failed('invalid_state_version')
  if (requestId && op !== 'run') return failed('invalid_request_id')
  const request = async body => {
    const reply = JSON.parse(await transport(JSON.stringify(body)))
    if (!reply || typeof reply !== 'object' || Array.isArray(reply) ||
        Object.hasOwn(reply, 'error') || reply.ok === false || reply.success === false) {
      const error = new Error('host request failed')
      error.publicCode = reply?.error
      throw error
    }
    return reply
  }
  let dispatched = false
  try {
    if (['find', 'find-archived'].includes(op) && argv.length <= 2) {
      const { runtime, apps } = await request({ op: 'list' })
      if (!Array.isArray(apps)) return failed('invalid_catalog')
      return { status: 'completed', runtime, result: catalog(apps, id ?? '', op === 'find-archived') }
    }
    if (!id || !appId.test(id)) return failed('invalid_app')
    if (op === 'open' && argv.length === 2) {
      const page = await request({ op: 'open', id })
      return page.opened === true ? { status: 'completed', presentation: launch(id) } : failed('not_opened')
    }
    if (op === 'receipt') {
      if (argv.length !== 3 || !validKey(action)) return failed('invalid_request_id')
      const record = await request({ op, id, requestId: action })
      if (record.requestId !== action || record.result?.sent !== true)
        return { status: 'unknown', requestId: action, error: 'check_before_retry' }
      return { status: 'sent_unconfirmed', id, requestId: action, action: record.action,
        version: record.version, revision: record.revision, result: record.result }
    }
    if (op === 'run') {
      if (!action || !actionId.test(action) || argv.length > 4 || input.includes('\0') ||
          Buffer.byteLength(input) > 8192) return failed('invalid_action')
    } else if (op === 'handoff') {
      if (argv.length !== 3 || Buffer.byteLength(action) > 4096) return failed('invalid_route')
    } else if (!['help', 'context'].includes(op) || argv.length !== 2) return failed('invalid_command')

    const info = await request({ op: 'status', id })
    if (info.id !== id || !info.current) return failed('app_not_found')
    if (pin && (pin.version !== info.current || pin.revision !== info.revision)) return failed('revision_conflict')
    const actions = (info.actions ?? []).map(({ id, description, effect }) =>
      ({ id, description, ...(effect ? { effect } : {}), granted: info.grants?.includes(id) === true }))
    const { lookup, context, routes, uiWhen } = info.agent ?? {}
    if (expectedStateVersion !== undefined && (info.stateVersions !== true || !context?.key ||
        lookup?.id === action || !info.actions?.some(a => a.id === action && a.effect === 'native.ir' &&
          a.stateKey === context.key))) return failed('unsupported_state_version')
    if (requestId && (!info.irReceipts || lookup?.id === action ||
        !info.actions?.some(a => a.id === action && a.effect === 'native.ir')))
      return failed('unsupported_request_id')
    const target = { id, version: info.current, expectedRevision: info.revision }
    if (lookup) actions.push({ ...lookup, type: 'lookup', available: info.indexed === true })
    if (op === 'help') return {
      status: 'completed', id, version: info.current, revision: info.revision, runtime: info.runtime,
      result: { description: info.description, actions, uiWhen, routes, context: context?.fields },
      presentation: launch(id),
    }
    if (op === 'handoff') {
      let ref
      try { ref = JSON.parse(action) } catch { return failed('invalid_route') }
      if (ref?.id !== id || ref.version !== info.current || ref.expectedRevision !== info.revision)
        return failed('revision_conflict')
      const targetRoute = handoff(info, ref.route)
      if (!targetRoute) return failed('invalid_route')
      const page = await request({ op: 'handoff', ...targetRoute })
      if (page.opened !== true || page.routeAccepted !== true || page.version !== info.current ||
          page.revision !== info.revision) return failed('page_route_unhandled')
      return { status: 'completed', id, version: page.version, presentation: launch(id) }
    }
    if (op === 'context' || lookup?.id === action) {
      if (!validRevision(info.revision)) return failed('invalid_reference')
      if (op === 'context' && !context) return failed('unsupported_context')
      if (op === 'run' && !info.indexed) return failed('missing_index')
      if (op === 'run' && (!input.trim() || input.length > 128)) return failed('invalid_query')
      const reply = await request(op === 'context' ? { op, ...target } : { op: 'lookup', ...target, action, input })
      if (!verified(info, reply)) return failed('revision_conflict')
      if (op === 'context') return { status: 'completed', id, version: info.current, revision: info.revision,
        ...(validRevision(reply.stateVersion) ? { stateVersion: reply.stateVersion } : {}), result: reply.result }
      const hits = reply.result.hits.map(({ title, snippet, route }) =>
        ({ title, snippet, handoff: handoff(info, route) }))
      if (hits.some(hit => !hit.handoff)) return failed('invalid_route')
      return { status: 'completed', id, version: info.current, action,
        result: { count: reply.result.count, hits }, presentation: { mode: hits.length ? 'handoff' : 'message' } }
    }
    if (!(info.runtime >= 5)) return failed('unsupported_runtime')
    const selected = actions.find(a => a.id === action)
    if (!selected) return failed('unknown_action')
    if (!selected.granted) return confirm(id)
    if (selected.effect === 'native.ir' && info.irReceipts === true) requestId ??= randomUUID()

    // Never retry. The host rechecks the activation and grant before dispatch.
    dispatched = true
    const bound = validRevision(info.revision)
    const reply = await request({ op: 'action', ...(bound ? target : { id }), action, input,
      expectedStateVersion,
      ...(requestId ? { requestId } : {}) })
    if (reply.version !== info.current || (bound && reply.revision !== info.revision) || typeof reply.output !== 'string') {
      return { status: 'unknown', error: 'unverified_result', requestId }
    }
    let result = reply.output
    try { result = JSON.parse(result) } catch { /* Plain text is valid module output. */ }
    const response = { id, action, version: reply.version, result, presentation: launch(id) }
    if (requestId) response.requestId = requestId
    if (result?.error || result?.ok === false || result?.sent === false) return { ...response, status: 'failed' }
    if (selected.effect === 'native.ir') {
      if (result?.sent !== true) return { status: 'unknown', error: 'unverified_result', requestId }
      return { ...response, status: 'sent_unconfirmed' }
    }
    if (['unknown', 'failed', 'needs_confirm', 'running', 'sent_unconfirmed'].includes(result?.status))
      return { ...response, status: result.status }
    const status = result?.sent === true && result.deviceConfirmed !== true ? 'sent_unconfirmed' : 'completed'
    const ref = handoff(info, result?.openRoute)
    if (ref && status === 'completed') response.presentation = { mode: 'handoff', handoff: ref }
    return { ...response, status }
  } catch (error) {
    if (op === 'receipt') return { status: 'unknown', requestId: action, error: 'check_before_retry' }
    if (dispatched && ['request_id_conflict', 'state_conflict'].includes(error.publicCode)) return failed(error.publicCode)
    if (!dispatched &&
        ['revision_conflict', 'page_route_unhandled', 'page_open_timeout', 'missing_index', 'invalid_agent_data', 'invalid_route', 'damaged_manifest'].includes(error.publicCode))
      return failed(error.publicCode)
    if (dispatched && error.publicCode === 'action_denied') return confirm(id)
    if (dispatched && ['ir_unavailable', 'invalid_ir_pattern', 'unsupported_ir_carrier_frequency'].includes(error.publicCode))
      return failed(error.publicCode)
    return dispatched ? { status: 'unknown', error: 'check_before_retry', requestId } : failed('host_request_failed')
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const answer = await agent(process.argv.slice(2))
  console.log(JSON.stringify(answer))
  if (['failed', 'unknown'].includes(answer.status)) process.exitCode = 1
}
