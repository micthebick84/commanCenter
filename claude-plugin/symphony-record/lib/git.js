'use strict'
// 읽기만 하는 git. 훅이 Claude Code를 붙잡지 않게 3초를 넘으면 버린다.
const { execFile } = require('node:child_process')
const LIMITS = require('./limits')

// Windows는 PATH보다 현재 폴더에서 먼저 프로그램을 찾는다. 저장소에 든 git.exe가 돌지 않게 한다.
process.env.NoDefaultCurrentDirectoryInExePath = '1'

const ALLOWED = {
  'rev-parse': () => true,
  'symbolic-ref': () => true,
  'for-each-ref': () => true,
  status: () => true,
  show: () => true,
  'merge-base': () => true,
  'check-ignore': () => true,
  remote: (sub) => sub === undefined || sub === 'get-url',
  config: (sub) => sub === '--get',
  reflog: (sub) => sub === 'show',
}

// longpaths: Windows 260자. quotePath·logOutputEncoding·showSignature: 사용자 설정이 출력을 바꾸지 않게.
// fsmonitor: 읽기 명령이 감시 프로세스를 띄우지 않게.
const CONFIG = [
  'core.longpaths=true',
  'core.quotePath=false',
  'core.fsmonitor=false',
  'i18n.logOutputEncoding=UTF-8',
  'log.showSignature=false',
].flatMap((c) => ['-c', c])

// 있으면 git이 cwd 대신 이것이 가리키는 저장소를 본다.
const REDIRECTS = new Set(['GIT_DIR', 'GIT_WORK_TREE', 'GIT_INDEX_FILE', 'GIT_COMMON_DIR', 'GIT_OBJECT_DIRECTORY', 'GIT_NAMESPACE'])

function environment() {
  const env = {}
  for (const [name, value] of Object.entries(process.env)) {
    if (!REDIRECTS.has(name.toUpperCase())) env[name] = value
  }
  return Object.assign(env, { GIT_OPTIONAL_LOCKS: '0', GIT_TERMINAL_PROMPT: '0', LC_ALL: 'C' })
}

/** Windows의 git은 런처 밑에 진짜 git이 있다. 런처가 살아 있을 때 트리째 끝내야 한다. */
function killTree(child) {
  return new Promise((resolve) => {
    if (process.platform !== 'win32') {
      child.kill('SIGKILL')
      resolve()
    } else if (child.pid === undefined || child.exitCode !== null || child.signalCode !== null) {
      resolve()
    } else {
      execFile('taskkill', ['/PID', String(child.pid), '/T', '/F'], { windowsHide: true, timeout: 5000 }, () => resolve())
    }
  })
}

/**
 * `root`에서 git을 부른다. 끝난 코드와 표준 출력을 주고, 3초를 넘겼거나 실행하지 못했으면 null.
 * `run`은 시험이 실행 파일·앞 인자를 바꾸는 자리다.
 */
async function git(root, args, run = {}) {
  const [command, sub] = args[0] === '--literal-pathspecs' ? args.slice(1) : args
  if (!Object.hasOwn(ALLOWED, command) || !ALLOWED[command](sub)) {
    throw new Error(`허용하지 않은 git 명령: ${args.join(' ')}`)
  }
  const { file = 'git', prefix = [], timeoutMs = LIMITS.gitTimeoutMs } = run
  return new Promise((resolve) => {
    let timedOut = false
    let timer
    const done = (value) => {
      clearTimeout(timer)
      resolve(value)
    }
    let child
    try {
      child = execFile(file, [...prefix, ...CONFIG, ...args], {
        cwd: root,
        env: environment(),
        encoding: 'utf8',
        maxBuffer: 32 * 1024 * 1024,
        windowsHide: true,
      }, (error, stdout) => {
        if (timedOut) return
        if (!error) done({ code: 0, out: stdout })
        else done(typeof error.code === 'number' ? { code: error.code, out: stdout } : null)
      })
    } catch {
      resolve(null) // 명령줄이 너무 길면 바로 던진다
      return
    }
    timer = setTimeout(async () => {
      timedOut = true
      await killTree(child)
      // 남은 손자가 파이프를 쥐고 있어도 훅 프로세스는 끝나야 한다.
      for (const stream of [child.stdin, child.stdout, child.stderr]) stream?.destroy()
      child.unref()
      done(null)
    }, timeoutMs)
  })
}

module.exports = { git }
