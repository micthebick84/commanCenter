'use strict'
// 기록 도구와 점검 도구를 주는 로컬 MCP 서버. 표준 입출력으로 줄마다 JSON-RPC 하나를 주고받는다.
// 표준 출력에는 답만 쓴다. 토큰·폴더 경로·레포 해시와 서버가 돌려준 글은 답에 옮기지 않는다.
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')
const LIMITS = require('../lib/limits')
const { repoOf, repoHash, editedSince } = require('../lib/repo')
const { post } = require('../lib/send')
const { openStore } = require('../lib/store')
const { version } = require('../package.json')

const PROTOCOLS = ['2025-11-25', '2025-06-18', '2024-11-05']

const TOOLS = [
  {
    name: 'report_work',
    description: '지금 하는 일을 심포니 작업 탭에 알린다. ' +
      '카탈로그 레포에서 할 일이 정해졌을 때 한 번, 다른 일로 넘어갈 때, 디자인을 시작할 때 부른다. 질문에 답만 할 때는 부르지 않는다.',
    inputSchema: {
      type: 'object',
      properties: {
        title: { type: 'string', description: '일의 제목' },
        summary: { type: 'string', description: '일의 짧은 설명' },
        design: { type: 'boolean', description: '디자인을 시작함' },
        steps_done: { type: 'integer', minimum: 0, description: '끝낸 단계 수' },
        steps_total: { type: 'integer', minimum: 1, maximum: 999, description: '전체 단계 수' },
        new_job: { type: 'boolean', description: '다른 일을 시작함' },
      },
    },
  },
  {
    name: 'check',
    description: '이 PC의 기록 연결을 점검한다.',
    inputSchema: {
      type: 'object',
      properties: { folder: { type: 'string', description: '지금 일하는 폴더의 절대 경로' } },
    },
  },
]

function versionLine(plugin, node) {
  const isOld = Number(node.split('.')[0]) < 18
  return `플러그인 ${plugin} · Node ${node}${isOld ? ' — Node 18 이상이 필요합니다' : ''}`
}

/** 설정을 안 넣은 PC에서는 빈 글이거나 자리표가 그대로 온다. */
const setting = (value = '') => (/^\$\{user_config\.[^}]*\}$/.test(value) ? '' : value)

/** 서버에 묻고 `[연결, 토큰]` 글과 서버가 기록을 받는다고 답했는지를 준다. */
async function ask(probe, { serverUrl, token }) {
  if (!serverUrl || !token) {
    return { connection: serverUrl ? '확인하지 않음(토큰이 비어 있음)' : '주소가 비어 있음', token: token ? '확인하지 못함' : '비어 있음' }
  }
  const { status, reply } = await post({ format: 1, plugin: version, items: [], probe }, { serverUrl, token })
  const isAccepted = status === 200 && Array.isArray(reply?.results) && Array.isArray(reply.unknownRepos)
  if (isAccepted) return { connection: '됨', token: '맞음', unknownRepos: reply.unknownRepos }
  if (status === 401) return { connection: '됨', token: '거절됨' }
  const connection = {
    'bad-url': '주소가 틀림(https 주소여야 함)',
    unreachable: '연결 안 됨',
    timeout: '5초 안에 답이 없음(주소는 맞을 수 있음 — 잠시 뒤 다시)',
    200: '답이 기록 서버의 것이 아님 — 주소 확인',
    404: '기록을 받는 주소가 없음(404) — 서버의 기록 기능이 꺼져 있거나 주소가 틀림',
  }[status] ?? `서버가 HTTP ${status}로 답함`
  return { connection, token: '확인하지 못함' }
}

const two = (n) => String(n).padStart(2, '0')
function when(ms) {
  const d = new Date(ms)
  return `${d.getFullYear()}-${two(d.getMonth() + 1)}-${two(d.getDate())} ${two(d.getHours())}:${two(d.getMinutes())}`
}

/**
 * 보관함에 점검 결과를 반영하고 보관함의 줄들을 준다. 서버가 받는다고 한 토큰은 앞서의 거절을, 받는다고 한 레포는
 * 하루 멈춤을 푼다. 보관함이 없으면 만들지 않는다.
 */
async function storeLines(isAccepted, knownRepo) {
  const dir = process.env.SYMPHONY_RECORD_HOME || path.join(os.homedir(), '.symphony-record')
  try {
    if (!fs.existsSync(dir)) return ['못 보낸 토막: 아직 기록한 것이 없음', '멈춘 레포: 없음']
    const store = openStore(dir)
    let isStored = true
    if (isAccepted) {
      isStored = await store.update(() => {
        if (store.rejectedToken()) store.rejectToken(null)
        if (knownRepo) store.unpause(knownRepo)
      })
    }
    const { count, oldestAt } = store.outbox.summary()
    const until = Object.values(store.paused())
    return [
      `못 보낸 토막: ${count}개${count ? `, 가장 오래된 것 ${when(oldestAt)}` : ''}`,
      `멈춘 레포: ${until.length ? `${until.length}개, 늦어도 ${when(Math.max(...until))}에 풀림` : '없음'}`,
      ...(isStored ? [] : ['보관함에 반영하지 못함 — 잠시 뒤 다시 점검']),
    ]
  } catch {
    return ['못 보낸 토막: 보관함을 읽을 수 없음', '멈춘 레포: 확인하지 못함']
  }
}

/**
 * 훅이 폴더를 볼 때와 같은 물음을 같은 제한으로 한 번 한다. `isSlow`면 git이 제때 답하지 않아 훅이 이 폴더에서 한 일을 적지 못한다.
 * git이 없거나 저장소가 아니어서 바로 실패한 것은 느린 것이 아니다.
 */
async function lookOnce(dir) {
  const asked = performance.now()
  const found = await repoOf(dir)
  const edited = await editedSince(found?.root ?? dir, Date.now())
  return { hash: repoHash(found?.remoteUrl), isSlow: !edited && performance.now() - asked >= LIMITS.gitTimeoutMs }
}

async function check({ folder }) {
  const dir = (typeof folder === 'string' && folder) || process.env.CLAUDE_PROJECT_DIR || process.cwd()
  const { hash, isSlow } = await lookOnce(dir)
  const settings = {
    serverUrl: setting(process.env.SYMPHONY_RECORD_SERVER_URL),
    token: setting(process.env.SYMPHONY_RECORD_TOKEN),
  }
  const { connection, token, unknownRepos } = await ask(hash ? [hash] : [], settings)
  const isKnown = Boolean(hash) && unknownRepos?.includes(hash) === false
  let repo = '원격을 셀 수 없음(git 저장소가 아니거나 원격 주소를 셀 수 없음)'
  if (hash) {
    repo = '확인하지 못함'
    if (unknownRepos) repo = isKnown ? '카탈로그에 있음' : '기록하지 않는 레포(카탈로그에 없거나 기본 브랜치가 없음)'
  }
  const lines = [
    versionLine(version, process.versions.node),
    `서버 연결: ${connection}`,
    `토큰: ${token}`,
    `이 폴더의 레포: ${repo}`,
    ...(isSlow ? [`이 폴더의 git이 ${LIMITS.gitTimeoutMs / 1000}초 안에 답하지 않아 기록하지 못함`] : []),
    ...(await storeLines(Boolean(unknownRepos), isKnown ? hash : null)),
  ]
  if (!settings.serverUrl || !settings.token) {
    lines.push('설정 넣기: claude plugin configure symphony-record@symphony (방법은 플러그인 README)')
  }
  return lines.join('\n')
}

const answer = (text, isError = false) => ({ content: [{ type: 'text', text }], ...(isError && { isError }) })

/** 도구를 부른다. 모르는 도구면 null. 값은 훅이 보내므로 `report_work`는 적지 않는다. */
async function callTool(name, args) {
  if (name === 'report_work') {
    return args.steps_done > args.steps_total
      ? answer('steps_done은 steps_total보다 클 수 없습니다', true)
      : answer('기록했습니다')
  }
  if (name !== 'check') return null
  try {
    return answer(await check(args))
  } catch {
    return answer('점검하지 못했습니다', true) // 오류 글에는 경로나 설정값이 섞일 수 있다
  }
}

const failure = (code, message) => ({ error: { code, message } })

async function respond(method, params) {
  switch (method) {
    case 'initialize': {
      const asked = params?.protocolVersion
      return {
        result: {
          protocolVersion: PROTOCOLS.includes(asked) ? asked : PROTOCOLS[0],
          capabilities: { tools: {} },
          serverInfo: { name: 'record', version },
        },
      }
    }
    case 'ping':
      return { result: {} }
    case 'tools/list':
      return { result: { tools: TOOLS } }
    case 'tools/call': {
      const result = await callTool(params?.name, params?.arguments ?? {})
      return result ? { result } : failure(-32602, 'Unknown tool')
    }
    default:
      return failure(-32601, 'Method not found')
  }
}

const write = (id, body) => process.stdout.write(`${JSON.stringify({ jsonrpc: '2.0', id, ...body })}\n`)

async function receive(line) {
  let message
  try {
    message = JSON.parse(line)
  } catch {
    write(null, failure(-32700, 'Parse error'))
    return
  }
  if (typeof message !== 'object' || message === null) {
    write(null, failure(-32600, 'Invalid Request'))
    return
  }
  // id가 없으면 알림, method가 없으면 답이다. 어느 쪽에도 답하지 않는다
  if (!('id' in message) || typeof message.method !== 'string') return
  write(message.id, await respond(message.method, message.params))
}

/** 입력이 닫히면 하던 답까지 쓰고 저절로 끝난다. */
function main() {
  process.removeAllListeners('warning') // Node의 경고(18의 fetch)가 표준 오류에 섞이지 않게
  process.stdout.on('error', () => process.exit(0)) // 읽는 쪽이 사라졌다
  let text = ''
  process.stdin.setEncoding('utf8').on('data', (part) => {
    const lines = (text + part).split('\n')
    text = lines.pop()
    for (const line of lines) {
      if (line.trim()) receive(line).catch(() => {})
    }
  })
}

if (require.main === module) main()

module.exports = { TOOLS, versionLine }
