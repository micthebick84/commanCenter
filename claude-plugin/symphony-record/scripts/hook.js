'use strict'
// 훅의 진입점. 기록은 덤이라 Claude Code를 방해하면 안 된다: 무엇이 잘못돼도 출력 없이 종료 코드 0이다.
// 그래서 다른 모듈을 불러오기 전에 입부터 막는다.
process.stdout.write = () => true
process.stderr.write = () => true
process.removeAllListeners('warning')
process.on('uncaughtException', () => process.exit(0))

const os = require('node:os')
const path = require('node:path')
const LIMITS = require('../lib/limits')

/** 프로세스가 시작한 때부터 `ms` 뒤에 무엇을 하고 있든 끝낸다. 할 일이 없으면 먼저 끝난다. */
const stopAfter = (ms) => setTimeout(() => process.exit(0), ms - performance.now()).unref()

async function main() {
  stopAfter(LIMITS.hookMs)
  // Windows는 어느 프로세스의 현재 폴더이면 지우지 못한다. 서버를 기다리는 동안 세션의 worktree를 붙잡지 않는다
  try {
    process.chdir(os.homedir())
  } catch {
    // 사용자 폴더로 갈 수 없으면 있던 자리에서 한다
  }
  // 기록하지 않을 때도 끝까지 읽는다. 먼저 끝나면 쓰던 쪽이 오류를 본다
  let text = ''
  for await (const part of process.stdin.setEncoding('utf8')) text += part

  const {
    CLAUDE_CODE_ENTRYPOINT: entrypoint = '',
    CLAUDE_PLUGIN_OPTION_SERVER_URL: serverUrl,
    CLAUDE_PLUGIN_OPTION_TOKEN: token,
    SYMPHONY_RECORD_HOME: home,
    SYMPHONY_RECORD_OFF: off,
  } = process.env
  if (entrypoint.startsWith('sdk-') || off === '1' || !serverUrl || !token) return

  const event = JSON.parse(text)
  const name = event.hook_event_name
  if (name === 'Interrupt') stopAfter(LIMITS.interruptMs)

  const { openStore } = require('../lib/store')
  const { applyEvent } = require('../lib/track')
  const { flush } = require('../lib/send')
  const store = openStore(home || path.join(os.homedir(), '.symphony-record'))
  // 늦게 끝난 훅이 나중 것을 덮지 않게, 적는 시각은 훅이 시작한 때다
  const { send } = await applyEvent(store, event, Math.floor(performance.timeOrigin), {
    expired: () => performance.now() > LIMITS.lookMs,
  })
  if (!send) return
  const { version } = require('../package.json')
  await flush(store, { serverUrl, token, pluginVersion: version, now: Date.now(), always: name === 'SessionStart' })
}

main().catch(() => {})
