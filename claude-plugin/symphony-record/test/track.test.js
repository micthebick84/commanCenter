'use strict'
const { execFileSync } = require('node:child_process')
const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const { describe, test } = require('node:test')
const { tempDir, remove, isolate, tempRepo } = require('./helpers/tempRepo')
const { openStore } = require('../lib/store')
const { applyEvent } = require('../lib/track')
const { repoHash } = require('../lib/repo')
const { headBranch } = require('../lib/snapshot')
const LIMITS = require('../lib/limits')

process.on('exit', isolate())

const HOUR = 60 * 60_000
const pause = (ms) => new Promise((resolve) => { setTimeout(resolve, ms) })
/** 훅은 고친 뒤에 뜨는 프로세스다. Windows에서는 파일의 시각이 바로 뒤에 잰 시각보다 1ms쯤 앞서기도 한다. */
const hookStart = () => Date.now() + 10
/**
 * 시계가 눈에 띄게 지날 때까지 기다린다. 잇달아 뜨는 훅은 따로 된 프로세스라 시작한 시각이 다르지만 시험은 같은 밀리초에
 * 보낼 수 있다. 리눅스에서는 파일의 시각이 바로 앞에 잰 시각보다 몇 ms 이르기도 하다.
 */
async function tick() {
  const from = Date.now()
  while (Date.now() < from + 12) await pause(4)
}
/** `ms` 전의 시각. 초까지만 쓴다 — Node 18의 utimes는 밀리초를 1쯤 작게 적기도 한다. */
const past = (ms) => new Date(Math.floor((Date.now() - ms) / 1000) * 1000)
const REPORT = 'mcp__plugin_symphony-record_record__report_work'
const url = (name) => `https://git.example.com/team/${name}.git`

/** 시각이 진짜인 저장소. tempRepo의 첫 커밋은 옛날이라 이 세션의 것으로 세지 않는다. */
function repoAt(t, name = 'shop', remote = url(name)) {
  const old = tempRepo(name)
  t.after(old.cleanup)
  if (remote) old.git('remote', 'add', 'origin', remote)
  return inFolder(old.root)
}

function inFolder(root) {
  const git = (...args) => execFileSync('git', args, { cwd: root, encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'] }).trim()
  return {
    root,
    git,
    fail: (...args) => assert.throws(() => git(...args)),
    write(rel, text = `${rel} ${Math.random()}\n`) {
      const file = path.join(root, rel)
      fs.mkdirSync(path.dirname(file), { recursive: true })
      fs.writeFileSync(file, text)
      return file
    },
    commit(message, ...files) {
      git('add', ...(files.length ? ['--', ...files] : ['-A']))
      git('commit', '-q', '-m', message)
      return git('rev-parse', 'HEAD')
    },
    worktree(rel, branch) {
      git('worktree', 'add', '-q', '-b', branch, rel)
      return inFolder(path.join(root, rel))
    },
  }
}

/** 훅을 하나씩 부르는 PC. */
function pc(t, cwd) {
  const home = tempDir()
  t.after(() => remove(home))
  const store = openStore(path.join(home, 'home'))
  const self = {
    store,
    session: 'S1',
    cwd,
    /** 보관함에 `times`번 적고 죽는 훅. */
    async dying(times, fire) {
      self.through = { ...store, update: (work) => (times-- > 0 ? store.update(work) : Promise.reject(new Error('죽음'))) }
      await fire().catch(() => {})
      delete self.through
    },
    /** 폴더를 볼 시간이 없던 훅. */
    async hurried(fire) {
      self.limits = { expired: () => true }
      await fire()
      delete self.limits
    },
    async fire(name, extra = {}, now = Date.now()) {
      try {
        return await applyEvent(self.through ?? store, {
          session_id: self.session, transcript_path: '/t/MARKtranscript.jsonl', cwd: self.cwd, permission_mode: 'default',
          hook_event_name: name, ...extra,
        }, now, self.limits)
      } finally {
        await tick()
      }
    },
    start: (source = 'startup', now) => self.fire('SessionStart', { source }, now),
    prompt: (now) => self.fire('UserPromptSubmit', { prompt: 'MARKprompt 비밀 이야기' }, now),
    tool: (tool, input, extra, now) => self.fire('PostToolUse', {
      tool_name: tool, tool_input: input, tool_response: {}, tool_use_id: 'toolu_1', duration_ms: 3, ...extra,
    }, now),
    edit: (file, extra, now) => self.tool('Edit', { file_path: file, old_string: 'MARKold', new_string: 'MARKnew' }, extra, now),
    skill: (name) => self.tool('Skill', { skill: name }),
    report: (input) => self.tool(REPORT, input),
    ask: () => self.fire('PreToolUse', { tool_name: 'AskUserQuestion', tool_input: { questions: [] }, tool_use_id: 'toolu_2' }),
    stop: (extra, now) => self.fire('Stop', { stop_hook_active: false, background_tasks: [], session_crons: [], ...extra }, now),
    items: () => store.outbox.list(),
    /** 마지막 토막의 세션 값. */
    last: () => self.items().at(-1)?.session,
    saved: () => store.session(self.session),
    /** 줄을 브랜치 이름으로. 뒤 토막의 값이 이긴다. */
    lines: () => Object.fromEntries(self.items().flatMap((i) => i.lines).map((l) => [l.branch, l])),
    /** 모두 보냈고 받아졌다. */
    sent: () => store.update(() => {
      for (const item of store.outbox.list()) {
        for (const l of item.lines) store.saveLine({ ...store.line(l), sentAt: Date.now() })
        store.outbox.remove(item)
      }
    }),
    /** 이 폴더를 본 지 1분이 지난 것으로 만든다. */
    minuteLater: () => store.update(() => {
      for (const l of store.lines()) store.saveLine({ ...l, checkedAt: l.checkedAt - LIMITS.lookEveryMs })
    }),
  }
  return self
}

describe('표의 줄마다', { concurrency: 4 }, () => {
  test('SessionStart: 처음 보는 세션의 시작 시각만 적고 언제나 보낸다', async (t) => {
    const p = pc(t, tempDir())
    t.after(() => remove(p.cwd))
    for (const source of ['startup', 'compact', 'clear', 'resume', 'fork']) {
      assert.deepEqual(await p.start(source), { send: true })
    }
    assert.equal(p.items().length, 0)
    const { startedAt } = p.saved()
    await p.start('resume', startedAt + 5000)
    assert.equal(p.saved().startedAt, startedAt)
  })

  test('UserPromptSubmit: 작업 중, 프롬프트는 어디에도 남지 않는다', async (t) => {
    const p = pc(t, repoAt(t).root)
    assert.deepEqual(await p.prompt(5000), { send: true })
    assert.deepEqual(p.last(), { id: 'S1', activity: 'WORKING', activityAt: 5000 })
    assert.equal(p.saved().turnAt, 5000)
    await p.prompt(6000)
    assert.equal(p.saved().turnAt, 5000, '턴의 시작은 비어 있을 때만 적는다')
    const all = fs.readdirSync(p.store.dir, { recursive: true, withFileTypes: true }).filter((f) => f.isFile())
    for (const f of all) assert.ok(!fs.readFileSync(path.join(f.parentPath ?? f.path, f.name), 'utf8').includes('MARK'))
  })

  test('스킬 신호', async (t) => {
    const repo = repoAt(t)
    const signals = {
      brainstorming: ['interviewAt', true],
      'writing-plans': ['planWrittenAt', false],
      'executing-plans': ['planExecAt', true],
      'subagent-driven-development': ['planExecAt', true],
    }
    for (const [skill, [field, opens]] of Object.entries(signals)) {
      for (const how of ['UserPromptExpansion', 'Skill']) {
        await t.test(`${how} ${skill}`, async (t) => {
          const p = pc(t, repo.root)
          await p.prompt()
          const now = Date.now()
          const { send } = how === 'Skill'
            ? await p.tool('Skill', { skill: `superpowers:${skill}` }, {}, now)
            : await p.fire('UserPromptExpansion', { expansion_type: 'slash_command', command_name: `superpowers:${skill}`, command_args: '', command_source: 'plugin', prompt: 'MARK' }, now)
          assert.equal(send, true)
          assert.equal(p.items().length, opens ? 2 : 1)
          assert.equal(p.last()[field], now)
          assert.equal(p.last().repo, repoHash(url('shop')))
        })
      }
    }
    await t.test('다른 스킬은 신호가 아니다', async (t) => {
      const p = pc(t, repo.root)
      for (const skill of ['superpowers:verification-before-completion', 'brainstorming', 'other:brainstorming', undefined]) {
        assert.deepEqual(await p.skill(skill), { send: false })
      }
      assert.equal(p.items().length, 0)
    })
  })

  test('선택 질문: 묻는 동안 답 기다리는 중, 답하면 작업 중', async (t) => {
    const p = pc(t, repoAt(t).root)
    await p.prompt()
    assert.deepEqual(await p.ask(), { send: true })
    assert.equal(p.last().activity, 'ASKING')
    assert.deepEqual(await p.tool('AskUserQuestion', {}), { send: true })
    assert.equal(p.last().activity, 'WORKING')
  })

  test('수정: 줄이 생기고 1분에 한 번만 git을 보고 보낸다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    const first = repo.write('src/a.js')
    const now = Date.now()
    assert.deepEqual(await p.edit(first, {}, now), { send: true })
    const { seq, checkout, ...line } = p.lines().main
    assert.deepEqual(line, { repo: repoHash(url('shop')), branch: 'main', session: 'S1', editedAt: now, dirty: true })
    assert.match(checkout, /^[0-9a-f]{32}$/)
    assert.ok(seq >= now)

    const second = repo.write('src/b.js')
    const next = Date.now()
    assert.deepEqual(await p.edit(second, {}, next), { send: false })
    const [stored] = p.store.lines()
    assert.equal(stored.editedAt, next, '보관함에는 적힌다')
    assert.deepEqual(Object.keys(stored.files).sort(), ['src/a.js', 'src/b.js'])
    assert.equal(p.lines().main.editedAt, now)

    await p.minuteLater()
    assert.deepEqual(await p.edit(repo.write('src/b.js')), { send: true })
    assert.ok(p.lines().main.editedAt > next)
    await p.tool('NotebookEdit', { notebook_path: repo.write('n.ipynb') })
    assert.ok('n.ipynb' in p.store.lines()[0].files)
  })

  test('폴더 표시는 경로를 적는 법과 상관없이 같다', async (t) => {
    const repo = repoAt(t)
    repo.write('src/a.js')
    const p = pc(t, path.join(repo.root, 'src'))
    await p.prompt()
    const odd = process.platform === 'win32' ? `${repo.root.toUpperCase()}\\src/a.js` : `${repo.root}/src/../src/a.js`
    await p.edit(odd)
    await p.stop()
    assert.equal(p.store.lines().length, 1)
    assert.deepEqual(Object.keys(p.store.lines()[0].files), ['src/a.js'])
  })

  test('report_work: 제목·설명·디자인·진행 수', async (t) => {
    const p = pc(t, repoAt(t).root)
    await p.prompt()
    const now = Date.now()
    const { send } = await p.tool(REPORT, { title: '로그인  고침 token=FAKEvalue', summary: '가'.repeat(400), design: true, steps_done: 1, steps_total: 3 }, {}, now)
    assert.equal(send, true)
    assert.equal(p.items().length, 1)
    assert.deepEqual(p.last(), {
      id: 'S1', repo: repoHash(url('shop')), activity: 'WORKING', activityAt: p.last().activityAt, reportAt: now, designAt: now,
      reportTitle: '로그인 고침 token=***', reportSummary: '가'.repeat(300),
    })
    assert.deepEqual(p.store.lines(), [], '고친 줄이 없으면 진행 수를 싣지 않는다')
    await p.report({ design: false })
    assert.equal(p.last().designAt, now)
    assert.equal(p.last().reportTitle, '로그인 고침 token=***', '빠진 칸은 앞 값 그대로')
  })

  test('거의 함께 온 보고 둘은 거꾸로 적혀도 서로의 것을 지우지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await p.report({ title: '앞일', summary: '앞일 설명' })
    const first = Date.now()
    await p.tool(REPORT, { design: true, summary: '새 일 설명', steps_done: 2, steps_total: 3 }, {}, first + 1)
    assert.deepEqual(await p.tool(REPORT, { new_job: true, title: '새 일', steps_done: 1, steps_total: 3 }, {}, first), { send: true })
    const { reportAt, designAt, newJobAt, reportTitle, reportSummary } = p.last()
    assert.deepEqual([reportAt, designAt, newJobAt], [first + 1, first + 1, first])
    assert.deepEqual([reportTitle, reportSummary], ['새 일', '새 일 설명'])
    assert.equal(p.items().length, 2, '새 일은 새 토막을 연다')
    assert.equal(p.items()[0].session.reportTitle, '앞일')
    assert.equal(p.lines().main.stepsDone, 2)

    await t.test('먼저 시작한 앞일의 보고가 늦게 적히면 새 일의 제목이 되지 않는다', async () => {
      await p.tool(REPORT, { title: '앞일의 마지막 제목' }, {}, first - 1)
      assert.equal(p.last().reportTitle, '새 일')
    })
    await t.test('새 일이 제목 없이 열렸어도 앞일의 늦은 제목을 붙이지 않는다', async () => {
      const now = first + 100
      await p.tool(REPORT, { new_job: true }, {}, now)
      await p.tool(REPORT, { title: '앞일의 마지막 제목' }, {}, now - 1)
      assert.equal(p.last().reportTitle, undefined)
    })
    await t.test('제목만 새로 알리는 늦은 보고', async () => {
      const now = first + 200
      await p.tool(REPORT, { design: true }, {}, now + 1)
      assert.deepEqual(await p.tool(REPORT, { title: '더 나은 제목' }, {}, now), { send: true })
      assert.deepEqual([p.last().reportTitle, p.last().reportAt], ['더 나은 제목', now + 1])
      await p.tool(REPORT, { title: '늦게 온 옛 제목' }, {}, now - 1)
      assert.equal(p.last().reportTitle, '더 나은 제목')
    })
  })

  test('늦게 적힌 계획 작성 신호는 그 뒤에 쓴 문서의 제목을 지우지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    const now = Date.now()
    await p.edit(repo.write('docs/superpowers/plans/p.md', '# 새 계획\n'), {}, now + 1)
    await p.tool('Skill', { skill: 'superpowers:writing-plans' }, {}, now)
    assert.equal(p.last().docTitle, '새 계획')
  })

  test('보고한 진행 수는 마지막으로 고친 줄에', async (t) => {
    const a = repoAt(t, 'a')
    const b = repoAt(t, 'b')
    const p = pc(t, a.root)
    await p.prompt()
    await p.edit(a.write('x.js'))
    await p.edit(b.write('x.js'))
    const now = Date.now()
    await p.tool(REPORT, { steps_done: 2, steps_total: 7 }, {}, now)
    const byRepo = Object.fromEntries(p.items().flatMap((i) => i.lines).map((l) => [l.repo, l]))
    const line = byRepo[repoHash(url('b'))]
    assert.deepEqual([line.stepsDone, line.stepsTotal, line.stepsAt], [2, 7, now])
    assert.equal(byRepo[repoHash(url('a'))].stepsDone, undefined)
    for (const bad of [{ steps_done: 3 }, { steps_done: 5, steps_total: 4 }, { steps_done: -1, steps_total: 4 },
      { steps_done: 1, steps_total: 1000 }, { steps_done: '1', steps_total: 4 }]) {
      await p.report(bad)
      assert.equal(p.store.line(line).steps.total, 7)
    }
  })

  test('new_job과 함께 온 진행 수는 새 토막에만 실린다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await p.report({ title: '다음 일', new_job: true, steps_done: 0, steps_total: 4 })
    const [before, after] = p.items()
    assert.equal(before.lines[0].stepsTotal, undefined)
    assert.equal(after.lines[0].stepsTotal, 4)
  })

  test('Stop: 쉬는 중, 고친 폴더와 현재 폴더, 진행 수', async (t) => {
    const a = repoAt(t, 'a')
    const b = repoAt(t, 'b')
    const p = pc(t, a.root)
    await p.prompt()
    await p.edit(b.write('x.js'))
    a.write('docs/superpowers/plans/p.md', '### Task 1\n### Task 2\n')
    a.write('.superpowers/sdd/p/progress.md', '# SDD ledger — plan: docs/superpowers/plans/p.md\nTask 1: complete\n')
    a.write('y.js')
    const now = Date.now()
    assert.deepEqual(await p.stop({}, now), { send: true })
    assert.deepEqual([p.last().activity, p.last().activityAt], ['IDLE', now])
    const byRepo = Object.fromEntries(p.items().flatMap((i) => i.lines).map((l) => [l.repo, l]))
    assert.deepEqual([byRepo[repoHash(url('a'))].stepsDone, byRepo[repoHash(url('a'))].stepsTotal], [1, 2])
    assert.equal(byRepo[repoHash(url('b'))].dirty, true)
    assert.equal(p.saved().turnAt, null)
    await p.fire('StopFailure', { error: 'rate_limit' }, now + 60_000)
    assert.equal(p.last().activityAt, now + 60_000)
  })

  test('Interrupt: 보관함에만 쉬는 중', async (t) => {
    const p = pc(t, repoAt(t).root)
    await p.prompt()
    const now = Date.now()
    assert.deepEqual(await p.fire('Interrupt', { interrupt_source: 'escape' }, now), { send: false })
    assert.deepEqual([p.last().activity, p.last().activityAt], ['IDLE', now])
    assert.ok(p.saved().turnAt, '턴의 시작은 남는다')
  })

  test('모르는 사건과 틀린 세션 이름은 아무것도 적지 않는다', async (t) => {
    const p = pc(t, repoAt(t).root)
    assert.deepEqual(await p.fire('SessionEnd'), { send: false })
    assert.deepEqual(await p.fire('PostToolUse', { tool_name: 'Bash', tool_input: {} }), { send: false })
    assert.deepEqual(await p.fire('UserPromptSubmit', { session_id: '../../x' }), { send: false })
    assert.deepEqual(await p.fire('UserPromptSubmit', { session_id: undefined }), { send: false })
    assert.deepEqual(await p.fire('PostToolUse', { tool_name: 'Edit' }), { send: false })
    for (const name of ['PreToolUse', 'PostToolUse']) {
      assert.deepEqual(await p.fire(name, { tool_name: 'ExitPlanMode', tool_input: { plan: 'MARK' } }), { send: false })
    }
    assert.deepEqual(p.store.sessions(), [])
  })

  test('SessionStart 없이 붙은 세션도 기록된다', async (t) => {
    const repo = repoAt(t)
    for (const first of ['prompt', 'edit', 'stop']) {
      const p = pc(t, repo.root)
      p.session = first
      const now = Date.now()
      if (first === 'edit') await p.edit(repo.write('a.js'), {}, now)
      else await p[first](first === 'stop' ? {} : now, now)
      assert.ok(p.saved().startedAt <= Date.now())
      await p.edit(repo.write('a.js'))
      await p.stop()
      assert.equal(p.lines().main.dirty, true)
    }
  })
})

describe('문서', { concurrency: 4 }, () => {
  test('문서만 고치면 신호가 없다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    for (const rel of ['docs/superpowers/specs/s.md', 'docs/guide.txt', 'README.md', 'src/notes.MD']) {
      assert.deepEqual(await p.edit(repo.write(rel, '# 로그인 — 설계\n')), { send: rel.includes('superpowers') })
    }
    assert.equal(p.items().length, 0)
    assert.deepEqual(p.store.lines(), [])
    assert.equal(p.saved().docTitle, '로그인')
    assert.equal(p.saved().planWrittenAt, undefined)
  })

  test('인터뷰 뒤에 쓴 스펙·계획은 계획 작성 신호와 제목이 된다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.skill('superpowers:brainstorming')
    await p.edit(repo.write('docs/superpowers/specs/s.md', '# 로그인 — 설계\n'))
    assert.equal(p.last().docTitle, '로그인')
    const first = p.last().planWrittenAt
    const now = Date.now()
    assert.deepEqual(await p.edit(repo.write('docs/superpowers/plans/p.md', '# 로그인 고침 Implementation Plan\n'), {}, now), { send: false })
    assert.equal(p.last().docTitle, '로그인 고침')
    assert.ok(now > first)
    assert.equal(p.last().planWrittenAt, now, '제목을 바꾸면 시각도 올린다')
    await p.edit(repo.write('docs/superpowers/plans/old/p.md', '# 다른 것\n'))
    assert.equal(p.last().docTitle, '로그인 고침', '바로 아래의 문서만')
    assert.deepEqual(p.store.lines(), [])
  })

  test('세션 신호의 레포는 문서를 쓴 저장소', async (t) => {
    const p = pc(t, repoAt(t, 'cwd').root)
    const other = repoAt(t, 'other')
    await p.skill('superpowers:writing-plans')
    assert.equal(p.last().repo, repoHash(url('cwd')))
    await p.edit(other.write('docs/superpowers/plans/p.md', '# 계획\n'))
    assert.equal(p.last().repo, repoHash(url('other')))
    await p.stop()
    assert.equal(p.last().repo, repoHash(url('other')))
  })

  test('새 일에는 앞일의 제목을 싣지 않는다', async (t) => {
    const repo = repoAt(t)
    for (const next of [(p) => p.skill('superpowers:brainstorming'), (p) => p.report({ new_job: true })]) {
      const p = pc(t, repo.root)
      await p.skill('superpowers:brainstorming')
      await p.edit(repo.write('docs/superpowers/plans/p.md', '# 앞일\n'))
      await p.report({ title: '앞일 제목', summary: '앞일 설명' })
      const before = p.last()
      assert.deepEqual([before.docTitle, before.reportTitle, before.reportSummary], ['앞일', '앞일 제목', '앞일 설명'])
      await next(p)
      const after = p.last()
      assert.deepEqual([after.docTitle, after.reportTitle, after.reportSummary], [undefined, undefined, undefined])
      assert.deepEqual(p.items().at(-2).session, before, '앞 토막은 그대로')
    }
  })

  test('계획부터 쓰는 다음 일은 앞일의 문서 제목으로 시작하지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.skill('superpowers:writing-plans')
    await p.edit(repo.write('docs/superpowers/plans/p.md', '# 앞일\n'))
    await p.skill('superpowers:writing-plans')
    assert.equal(p.last().docTitle, '앞일', '안 보낸 토막이 있으면 그 제목은 아직 서버에 없다')
    await p.sent()
    await p.skill('superpowers:writing-plans')
    assert.equal(p.last().docTitle, undefined)
  })
})

describe('셸로 고친 파일', { concurrency: 4 }, () => {
  test('셸로만 고치고 끝난 턴이면 줄이 생기고 수정이 남았다고 나간다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    const file = repo.write('src/a.js')
    await p.stop()
    const line = p.lines().main
    assert.equal(line.dirty, true)
    assert.equal(line.session, 'S1')
    assert.equal(line.editedAt, Math.floor(fs.statSync(file).mtimeMs))
  })

  test('턴 전에 고쳐 둔 로컬 설정 파일은 세지 않는다', async (t) => {
    const repo = repoAt(t)
    const old = new Date(Date.now() - HOUR)
    fs.utimesSync(repo.write('local.properties'), old, old)
    const p = pc(t, repo.root)
    await p.start()
    await p.prompt()
    await p.stop()
    assert.deepEqual(p.store.lines(), [])
    await p.prompt()
    repo.write('a.js')
    await p.stop()
    assert.deepEqual(Object.keys(p.store.lines()[0].files), ['a.js'])
  })

  test('질문만 한 턴은 줄을 만들지 않는다', async (t) => {
    const p = pc(t, repoAt(t).root)
    await p.start()
    await p.prompt()
    assert.deepEqual(await p.stop(), { send: true })
    assert.deepEqual(p.store.lines(), [])
    assert.deepEqual(p.items().map((i) => i.lines), [[]])
  })

  test('수정 훅이 이미 본 파일은 시각을 바꾸지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    const file = repo.write('a.js')
    const now = hookStart()
    await p.edit(file, {}, now)
    await p.stop()
    assert.equal(p.lines().main.editedAt, now)
  })

  test('셸로 고치고 같은 턴에 커밋하면 수정 없음과 내 커밋이 나간다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    repo.write('a.js')
    const sha = repo.commit('셸로 고침')
    await p.stop()
    const line = p.lines().main
    assert.deepEqual([line.dirty, line.ownSha, line.ownTitle, line.editedAt], [false, sha, '셸로 고침', undefined])
    assert.equal(typeof line.ownAt, 'number')
  })

  const RUNNING = { background_tasks: [{ id: 'task-1', type: 'shell', status: 'running', description: 'MARK', command: 'MARK' }] }

  test('배경 작업이 돌면 쉬는 중이 아니다', async (t) => {
    const p = pc(t, repoAt(t).root)
    await p.prompt()
    await p.stop(RUNNING)
    assert.equal(p.last().activity, 'WORKING')
    await p.stop({ background_tasks: [{ ...RUNNING.background_tasks[0], status: 'completed' }] })
    assert.equal(p.last().activity, 'IDLE')
  })

  test('배경 작업이 도는 채로 끝난 턴의 수정은 다음 Stop에서 센다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    const started = Date.now() - HOUR
    await p.prompt(started)
    await p.stop(RUNNING)
    assert.equal(p.saved().turnAt, started)
    const at = past(HOUR / 2)
    fs.utimesSync(repo.write('a.js'), at, at)
    await p.prompt()
    await p.stop()
    assert.equal(p.lines().main.editedAt, at.getTime())
  })

  test('멈춘(Interrupt) 턴의 수정은 다음 Stop에서 센다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt(Date.now() - HOUR)
    const at = past(HOUR / 2)
    fs.utimesSync(repo.write('a.js'), at, at)
    await p.fire('Interrupt', { interrupt_source: 'escape' })
    await p.prompt()
    await p.stop()
    assert.equal(p.lines().main.editedAt, at.getTime())
  })

  test('프롬프트 훅 없이 시작한 턴은 앞 Stop부터 본다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt(Date.now() - 2 * HOUR)
    await p.stop({}, Date.now() - HOUR)
    const before = new Date(Date.now() - 1.5 * HOUR)
    fs.utimesSync(repo.write('before.js'), before, before)
    repo.write('after.js')
    await p.stop()
    assert.deepEqual(Object.keys(p.store.lines()[0].files), ['after.js'])
  })

  test('옆 세션이 같은 폴더에서 작업 중이면 이번에는 세지 않고 다음에 센다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.fire('UserPromptSubmit', { session_id: 'S2', cwd: path.join(repo.root, '.') })
    await p.prompt()
    repo.write('a.js')
    await p.stop()
    assert.deepEqual(p.store.lines(), [])
    assert.ok(p.saved().turnAt)
    await p.fire('Stop', { session_id: 'S2', background_tasks: [] })
    assert.equal(p.lines().main.session, 'S2', '그 세션이 자기 Stop에서 센다')
    repo.write('b.js')
    await p.stop()
    assert.equal(p.lines().main.session, 'S1')

    await t.test('12시간 넘게 조용한 옆 세션은 믿지 않는다', async (t) => {
      const q = pc(t, repo.root)
      await q.fire('UserPromptSubmit', { session_id: 'S2' }, Date.now() - 13 * HOUR)
      await q.prompt()
      repo.write('c.js')
      await q.stop()
      assert.equal(q.lines().main.dirty, true)
    })
  })

  test('옆 세션의 턴이 시작되기 전에 고친 것은 지금 센다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt(Date.now() - 2 * HOUR)
    const mine = past(1.5 * HOUR)
    fs.utimesSync(repo.write('mine.js'), mine, mine)
    await p.fire('UserPromptSubmit', { session_id: 'S2' }, Date.now() - HOUR)
    repo.write('unknown.js')
    await p.stop()
    const line = p.lines().main
    assert.deepEqual([line.session, line.editedAt, line.dirty], ['S1', mine.getTime(), true])
    assert.deepEqual(Object.keys(p.store.line(line).files), ['mine.js'])
    assert.ok(p.saved().turnAt, '나머지는 옆 세션이 끝난 뒤에 본다')
  })

  describe('이 턴에 있었던 폴더', { concurrency: 4 }, () => {
    /** worktree에서 턴을 시작하고, 거기서 `work`를 한 뒤 본 폴더로 돌아와 끝낸다. */
    async function passBy(t, work, options = ['-b', 'feat-x']) {
      const repo = repoAt(t)
      const root = path.join(repo.root, '.claude', 'worktrees', 'feat-x')
      repo.git('worktree', 'add', '-q', ...options, root)
      const tree = inFolder(root)
      const p = pc(t, root)
      await p.start()
      await p.prompt()
      const result = work(tree)
      p.cwd = repo.root
      await p.stop()
      return { repo, tree, p, result }
    }

    test('셸로만 고치고 커밋한 뒤 떠났어도 그 커밋이 실린다', async (t) => {
      const { p, result: sha } = await passBy(t, (tree) => {
        tree.write('a.js')
        return tree.commit('셸로')
      })
      assert.deepEqual([p.lines()['feat-x'].ownSha, p.lines()['feat-x'].dirty], [sha, false])
      assert.equal(p.saved().turnAt, null)
    })

    test('셸로 고친 채 떠난 폴더는 그 뒤의 턴에서도 본다', async (t) => {
      const { p, tree } = await passBy(t, (tree) => tree.write('a.js'))
      assert.equal(p.lines()['feat-x'].dirty, true)
      const sha = tree.commit('나중에')
      await p.prompt()
      await p.stop()
      assert.deepEqual([p.lines()['feat-x'].ownSha, p.lines()['feat-x'].dirty], [sha, false])
    })

    test('거쳐 가기만 한 폴더는 못 봐도 턴을 붙들지 않고, 다음 턴에는 보지 않는다', async (t) => {
      const { p, repo, tree } = await passBy(t, () => {}, ['--detach'])
      assert.equal(p.saved().turnAt, null)
      tree.git('checkout', '-q', '-b', 'feat-x')
      await p.prompt()
      tree.write('사람이.js')
      repo.write('a.js')
      await p.stop()
      assert.deepEqual(Object.keys(p.lines()), ['main'])
    })

    test('하위 에이전트의 현재 폴더는 세지 않는다', async (t) => {
      const repo = repoAt(t)
      const tree = repo.worktree('.claude/worktrees/feat-x', 'feat-x')
      const p = pc(t, repo.root)
      await p.prompt()
      await p.fire('PostToolUse', { tool_name: 'AskUserQuestion', agent_id: 'a1', cwd: tree.root })
      tree.write('a.js')
      await p.stop()
      assert.deepEqual(p.store.lines(), [])
    })
  })

  test('new_job 직전에 셸로 고친 것은 새 신호 전의 줄 값으로 실린다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    repo.write('a.js')
    await tick()
    await p.report({ new_job: true })
    const [before, after] = p.items()
    assert.equal(before.session.newJobAt, undefined)
    assert.equal(before.lines[0].dirty, true)
    assert.deepEqual(after.lines, before.lines, '같은 값은 순번도 같다')
    assert.ok(before.seq < after.seq)
  })
})

describe('진행 기록', { concurrency: 4 }, () => {
  const LEDGER = '.superpowers/sdd/p/progress.md'
  const ledger = (done) => ['# SDD ledger — plan: docs/superpowers/plans/p.md', ...Array.from({ length: done }, (_, i) => `- Task ${i + 1}: complete`), ''].join('\n')

  /** 진행 기록이 이미 있는 저장소. `ago` 전에 1/3까지 적었다. */
  function planned(t, ago) {
    const repo = repoAt(t)
    repo.write('.gitignore', '.superpowers/\ndocs/\n')
    repo.commit('무시')
    repo.write('docs/superpowers/plans/p.md', '### Task 1\n### Task 2\n### Task 3\n')
    const at = new Date(Date.now() - ago)
    fs.utimesSync(repo.write(LEDGER, ledger(1)), at, at)
    return repo
  }
  const steps = (line) => [line.stepsDone, line.stepsTotal]

  test('이 폴더에서 일을 시작하기 전의 기록은 싣지 않고, 바뀐 뒤부터 싣는다', async (t) => {
    const repo = planned(t, HOUR)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await p.stop()
    assert.deepEqual(steps(p.lines().main), [undefined, undefined])
    await p.prompt()
    repo.write(LEDGER, ledger(2))
    await p.stop()
    assert.deepEqual(steps(p.lines().main), [2, 3])
  })

  test('앞일의 기록은 새 브랜치에 실리지 않고, 이미 실린 수는 남는다', async (t) => {
    const repo = planned(t, 0)
    const p = pc(t, repo.root)
    await p.prompt(Date.now() - HOUR)
    await p.edit(repo.write('a.js'))
    repo.write(LEDGER, ledger(2))
    repo.commit('앞일')
    await p.stop()
    assert.deepEqual(steps(p.lines().main), [2, 3])
    await tick()
    await p.prompt()
    repo.git('checkout', '-q', '-b', 'next')
    await p.edit(repo.write('b.js'))
    await p.stop()
    assert.deepEqual(steps(p.lines().next), [undefined, undefined])
    assert.deepEqual(steps(p.lines().main), [2, 3])
  })

  test('Stop 없이 끊긴 턴에 적은 기록은 다음 세션이 싣는다', async (t) => {
    const repo = planned(t, HOUR)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    repo.write(LEDGER, ledger(2))
    await tick()
    p.session = 'S2'
    await p.start()
    await p.prompt()
    await p.stop()
    assert.deepEqual(steps(p.lines().main), [2, 3])
  })

  test('남은 수정이 새 브랜치로 옮겨 가면 진행 수도 간다', async (t) => {
    const repo = planned(t, 0)
    const p = pc(t, repo.root)
    await p.prompt(Date.now() - HOUR)
    await p.edit(repo.write('a.js'))
    await p.stop()
    repo.git('checkout', '-q', '-b', 'fix/a')
    await p.prompt()
    await p.stop()
    assert.deepEqual(steps(p.lines()['fix/a']), [1, 3])
    assert.equal(p.store.line({ ...p.lines().main }).steps, undefined)
  })
})

describe('브랜치', { concurrency: 4 }, () => {
  test('고친 파일이 남은 채 브랜치를 바꾸면 그 파일과 시각이 새 줄로 가고 앞 줄은 수정 없음', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    const file = repo.write('a.js')
    const now = hookStart()
    await p.edit(file, {}, now)
    repo.git('checkout', '-q', '-b', 'fix/a')
    await p.stop()
    const { main, 'fix/a': fix } = p.lines()
    assert.deepEqual([main.dirty, main.editedAt], [false, undefined])
    assert.deepEqual([fix.dirty, fix.editedAt, fix.session], [true, now, 'S1'])
    assert.deepEqual(p.items().at(-1).lines.map((l) => l.branch), ['main', 'fix/a'], '앞 줄을 먼저 싣는다')
    assert.deepEqual(p.store.line(main).files, {})
    assert.deepEqual(p.store.line(fix).files, { 'a.js': now })
    await p.report({ steps_done: 1, steps_total: 2 })
    assert.equal(p.lines()['fix/a'].stepsDone, 1, '마지막으로 고친 줄도 따라간다')
  })

  test('1분 안에 브랜치를 바꿔 고친 것도 새 줄로 간다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    repo.commit('main에서')
    repo.git('checkout', '-q', '-b', 'fix/a')
    const file = repo.write('b.js')
    const now = Date.now()
    assert.deepEqual(await p.edit(file, {}, now), { send: true }, '새 줄은 처음 본다')
    assert.deepEqual([p.lines()['fix/a'].editedAt, p.lines()['fix/a'].dirty], [now, true])
    assert.equal(p.lines().main.dirty, false)
    assert.notEqual(p.lines().main.editedAt, undefined)
  })

  test('첫 확인이 끝나기 전에 브랜치를 바꿔도 앞 수정이 두 줄에 나뉘지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.hurried(() => p.edit(repo.write('a.js')))
    assert.deepEqual(p.store.lines().map((l) => [l.branch, l.head]), [['main', undefined]])
    repo.git('checkout', '-q', '-b', 'fix/a')
    await p.hurried(() => p.edit(repo.write('b.js')))
    repo.git('checkout', '-q', '-b', 'fix/b')
    const now = hookStart()
    await p.edit(repo.write('c.js'), {}, now)
    const { main, 'fix/a': a, 'fix/b': b } = p.lines()
    assert.deepEqual([main, a].filter(Boolean).map((l) => [l.dirty, l.editedAt]).filter(([dirty, at]) => dirty || at), [])
    assert.deepEqual([b.dirty, b.editedAt, b.session], [true, now, 'S1'])
    assert.deepEqual(Object.keys(p.store.line(b).files).sort(), ['a.js', 'b.js', 'c.js'])
    assert.ok(p.store.lines().filter((l) => l.branch !== 'fix/b').every((l) => !l.editedAt && !Object.keys(l.files).length))
  })

  test('이름을 바꾼 브랜치로 남은 수정이 따라간다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    repo.git('checkout', '-q', '-b', 'fix/a')
    const now = hookStart()
    await p.edit(repo.write('a.js'), {}, now)
    repo.git('branch', '-m', 'fix/better')
    await p.stop()
    assert.deepEqual([p.lines()['fix/better'].dirty, p.lines()['fix/better'].editedAt], [true, now])
    assert.deepEqual([p.lines()['fix/a'].dirty, p.lines()['fix/a'].editedAt], [false, undefined])
  })

  test('첫 확인이 끝나기 전에 이름을 바꿔도 앞 수정이 따라간다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    repo.git('checkout', '-q', '-b', 'fix/a')
    await p.prompt()
    await p.hurried(() => p.edit(repo.write('a.js')))
    repo.git('branch', '-m', 'fix/better')
    await p.stop()
    assert.deepEqual(Object.keys(p.lines()), ['fix/better'])
    assert.deepEqual(Object.keys(p.store.line({ ...p.lines()['fix/better'], branch: 'fix/a' }).files), [])
  })

  test('남은 파일이 없으면 시각도 옮기지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    const file = repo.write('a.js')
    const now = Date.now()
    await p.edit(file, {}, now)
    const sha = repo.commit('main에서')
    repo.git('checkout', '-q', '-b', 'fix/a')
    await p.stop()
    assert.deepEqual([p.lines().main.editedAt, p.lines().main.ownSha, p.lines().main.dirty], [now, sha, false])
    assert.equal(p.lines()['fix/a']?.editedAt, undefined)
  })

  test('한 턴에 브랜치를 만들어 커밋하고 돌아오면 그 브랜치의 줄이 내 커밋과 함께 실리고 지금 줄은 수정 없음', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    repo.git('checkout', '-q', '-b', 'fix/a')
    const sha = repo.commit('고침')
    repo.git('checkout', '-q', 'main')
    await p.stop()
    assert.deepEqual([p.lines()['fix/a'].ownSha, p.lines()['fix/a'].dirty], [sha, false])
    assert.equal(p.lines().main.dirty, false)
    assert.deepEqual(p.items().at(-1).lines.map((l) => l.branch).sort(), ['fix/a', 'main'])
  })

  test('세션 사이에 손으로 다른 브랜치에 커밋하고 돌아온 것도 다음 확인 때 실린다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await p.stop()
    await p.sent()
    repo.git('checkout', '-q', '-b', 'fix/a')
    const sha = repo.commit('손으로')
    repo.git('checkout', '-q', 'main')
    p.session = 'S2'
    p.cwd = path.dirname(repo.root)
    assert.deepEqual(await p.start('startup', Date.now() + 2000), { send: true })
    assert.deepEqual([p.lines()['fix/a'].ownSha, p.lines()['fix/a'].session], [sha, 'S1'], '남아 있던 수정을 한 세션의 일이다')
    assert.deepEqual([p.lines().main.dirty, p.lines().main.session], [false, 'S1'])
    assert.equal(p.last().activity, undefined, '세션을 연 것만으로는 활동이 없다')
  })

  test('앞 세션이 다 커밋한 뒤 새 브랜치에서 셸로 한 일은 지금 세션의 것이다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    repo.commit('다 커밋')
    await p.stop()
    p.session = 'S2'
    await p.prompt()
    repo.git('checkout', '-q', '-b', 'fix/b')
    repo.write('b.js')
    repo.commit('셸로')
    await p.stop()
    assert.deepEqual([p.lines().main.session, p.lines()['fix/b'].session], ['S1', 'S2'])
  })

  test('구경만 한 브랜치는 싣지 않는다', async (t) => {
    const repo = repoAt(t)
    repo.git('branch', 'other')
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    repo.git('checkout', '-q', 'other')
    repo.git('checkout', '-q', 'main')
    await p.stop()
    assert.deepEqual(Object.keys(p.lines()), ['main'])
    assert.equal(p.store.lines().length, 1)
  })

  test('SessionStart는 14일 안에 보낸 줄 10개까지 다시 본다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, tempDir())
    t.after(() => remove(p.cwd))
    await p.edit(repo.write('a.js'))
    await p.sent()
    repo.commit('밖에서')
    const day = 24 * HOUR
    await p.store.update(() => {
      const [line] = p.store.lines()
      p.store.saveLine({ ...line, sentAt: Date.now() - 15 * day })
    })
    await p.start()
    assert.equal(p.items().length, 0, '오래전에 보낸 줄은 보지 않는다')
    await p.store.update(() => {
      const [line] = p.store.lines()
      p.store.saveLine({ ...line, sentAt: Date.now() - 13 * day })
      for (let i = 0; i < 12; i++) p.store.saveLine({ ...line, branch: `b${i}`, head: false, files: {}, sentAt: Date.now() - (i + 1) * 1000 })
    })
    await p.start()
    assert.equal(p.items()[0].lines.length, 11, '가까운 10개와 지금 브랜치')
    assert.equal(p.lines().main.dirty, false)
  })

  describe('세션을 열 때 다시 보기', { concurrency: 4 }, () => {
    /** S1이 고치고 끝낸 폴더. S2는 다른 폴더에서 오래전부터 열려 있다. */
    async function neighbours(t) {
      const theirs = repoAt(t, 'theirs')
      const mine = repoAt(t, 'mine')
      const p = pc(t, theirs.root)
      const other = { session_id: 'S2', cwd: mine.root }
      await p.fire('SessionStart', other, Date.now() - 2 * HOUR)
      await p.prompt()
      await p.edit(theirs.write('a.js'))
      await p.stop()
      await p.sent()
      return { p, theirs, mine, compact: () => p.fire('SessionStart', { ...other, source: 'compact' }) }
    }

    test('일하지 않은 폴더에서는 남아 있던 수정을 커밋한 것만 센다', async (t) => {
      const { p, theirs, compact } = await neighbours(t)
      theirs.git('checkout', '-q', '-b', 'by-hand')
      theirs.write('hand.js')
      theirs.commit('사람이 한 일', 'hand.js')
      theirs.git('checkout', '-q', 'main')
      await compact()
      assert.deepEqual(Object.keys(p.lines()), ['main'])
      const sha = theirs.commit('남은 수정')
      await p.sent()
      await compact()
      assert.deepEqual([p.lines().main.ownSha, p.lines().main.session, p.lines().main.dirty], [sha, 'S1', false])
    })

    test('다른 세션이 작업 중인 폴더는 건너뛴다', async (t) => {
      const { p, theirs, compact } = await neighbours(t)
      await p.prompt()
      theirs.git('checkout', '-q', '-b', 'fix/a')
      theirs.write('b.js')
      const sha = theirs.commit('셸로')
      theirs.git('checkout', '-q', 'main')
      await compact()
      assert.deepEqual(p.items().flatMap((i) => i.lines), [])
      await p.stop()
      assert.deepEqual([p.lines()['fix/a'].ownSha, p.lines()['fix/a'].session], [sha, 'S1'])
    })

    test('답을 기다리는 세션의 턴도 끝나지 않았다', async (t) => {
      const repo = repoAt(t)
      const p = pc(t, repo.root)
      await p.prompt()
      await p.edit(repo.write('a.js'))
      await p.sent()
      repo.git('checkout', '-q', '-b', 'fix/a')
      repo.write('b.js')
      const sha = repo.commit('셸로', 'b.js')
      repo.git('checkout', '-q', 'main')
      await pause(1100) // 브랜치를 옮긴 시각은 초까지만 안다
      await p.ask()
      await p.fire('SessionStart', { session_id: 'S2', source: 'startup' })
      await p.tool('AskUserQuestion', {})
      await p.stop()
      assert.deepEqual([p.lines()['fix/a']?.ownSha, p.lines()['fix/a']?.session], [sha, 'S1'])
    })

    test('열어만 둔 세션은 작업 중이 아니다', async (t) => {
      const repo = repoAt(t)
      const p = pc(t, repo.root)
      await p.prompt()
      await p.fire('SessionStart', { session_id: 'S2', source: 'startup' })
      repo.write('a.js')
      await p.stop()
      assert.equal(p.lines().main?.session, 'S1')
    })

    test('작업 중인 폴더의 줄은 10개에 들지 않는다', async (t) => {
      const { p, theirs, compact } = await neighbours(t)
      const busy = repoAt(t, 'busy')
      const other = { session_id: 'S3', cwd: busy.root }
      await p.fire('UserPromptSubmit', other)
      await p.edit(busy.write('a.js'), other)
      await p.sent()
      await p.store.update(() => {
        const line = p.store.lines().find((l) => l.root === busy.root)
        for (let i = 0; i < 10; i++) p.store.saveLine({ ...line, branch: `b${i}`, head: false, files: {}, sentAt: Date.now() + i })
      })
      const sha = theirs.commit('남은 수정')
      await compact()
      assert.deepEqual(p.items().flatMap((i) => i.lines).map((l) => l.ownSha), [sha])
    })

    test('자기가 일한 폴더에서는 압축 때도 셸로 한 커밋을 센다', async (t) => {
      const repo = repoAt(t)
      const p = pc(t, repo.root)
      await p.prompt()
      await p.edit(repo.write('a.js'))
      await p.sent()
      repo.write('b.js')
      const sha = repo.commit('셸로')
      p.cwd = path.dirname(repo.root)
      await p.start('compact')
      assert.equal(p.lines().main.ownSha, sha)
    })
  })

  describe('없어진 폴더', { concurrency: 4 }, () => {
    async function working(t) {
      const repo = repoAt(t)
      const tree = repo.worktree('.claude/worktrees/feat-x', 'feat-x')
      const p = pc(t, tree.root)
      await p.prompt()
      await p.edit(tree.write('a.js'))
      const drop = () => {
        repo.git('worktree', 'remove', '--force', tree.root)
        p.cwd = repo.root
      }
      return { repo, tree, p, drop }
    }

    test('한 턴에 고치고 커밋하고 지워도 그 커밋이 실린다', async (t) => {
      const { tree, p, drop } = await working(t)
      const sha = tree.commit('마지막')
      drop()
      await p.stop()
      const line = p.lines()['feat-x']
      assert.deepEqual([line.ownSha, line.ownTitle, line.dirty], [sha, '마지막', false])
      assert.deepEqual([p.saved().folders, p.saved().turnAt], [[], null])
    })

    test('마지막으로 본 뒤에 한 커밋까지 센다', async (t) => {
      const { tree, p, drop } = await working(t)
      tree.commit('첫째')
      await p.stop()
      await p.prompt()
      tree.write('b.js')
      const sha = tree.commit('둘째')
      drop()
      await p.stop()
      assert.equal(p.lines()['feat-x'].ownSha, sha)
    })

    test('세션 사이에 손으로 커밋하고 지운 것도 앞 세션의 일로 실린다', async (t) => {
      const { tree, p, drop } = await working(t)
      await p.stop()
      await p.sent()
      const sha = tree.commit('손으로')
      drop()
      p.session = 'S2'
      await p.start('startup', Date.now() + 2000)
      assert.deepEqual([p.lines()['feat-x'].ownSha, p.lines()['feat-x'].session, p.lines()['feat-x'].dirty], [sha, 'S1', false])
    })

    test('한 번도 못 보내고 없어진 수정은 카드가 되지 않는다', async (t) => {
      const repo = repoAt(t)
      const tree = repo.worktree('.claude/worktrees/feat-x', 'feat-x')
      const p = pc(t, tree.root)
      await p.prompt()
      await p.hurried(() => p.edit(tree.write('a.js')))
      repo.git('worktree', 'remove', '--force', tree.root)
      p.cwd = repo.root
      await p.stop()
      assert.deepEqual(p.items().flatMap((i) => i.lines), [])
      assert.deepEqual(p.saved().folders, [])
    })

    test('저장소가 통째로 없어지면 수정 없음만', async (t) => {
      const repo = repoAt(t)
      const p = pc(t, repo.root)
      await p.prompt()
      await p.edit(repo.write('a.js'))
      repo.commit('남지 않는 커밋')
      remove(repo.root)
      p.cwd = path.dirname(repo.root)
      await p.stop()
      assert.deepEqual([p.lines().main.dirty, p.lines().main.ownSha], [false, undefined])
    })

    test('드라이브가 빠진 것처럼 윗폴더까지 안 보이면 앞 값을 두고, 돌아오면 이어서 본다', async (t) => {
      const base = tempDir()
      t.after(() => remove(base))
      const drive = path.join(base, 'drive')
      fs.mkdirSync(drive)
      repoAt(t).git('clone', '-q', '.', path.join(drive, 'shop'))
      const repo = inFolder(path.join(drive, 'shop'))
      repo.git('remote', 'set-url', 'origin', url('shop'))
      const p = pc(t, repo.root)
      await p.prompt()
      await p.edit(repo.write('a.js'))
      await p.sent()
      const before = p.store.lines()
      fs.renameSync(drive, path.join(base, 'unplugged'))
      p.cwd = base
      await p.stop()
      assert.deepEqual(p.items().flatMap((i) => i.lines), [])
      assert.deepEqual(p.store.lines(), before)
      assert.deepEqual([p.saved().folders, p.saved().turnAt], [[repo.root], null])
      p.session = 'S2'
      await p.start()
      assert.deepEqual(p.store.lines(), before, '다시 보기에서도')
      p.session = 'S1'
      fs.renameSync(path.join(base, 'unplugged'), drive)
      const sha = repo.commit('돌아온 뒤')
      await p.prompt()
      await p.stop()
      assert.deepEqual([p.lines().main.ownSha, p.lines().main.dirty], [sha, false])
    })
  })

  test('폴더가 없어지면 수정 없음', async (t) => {
    const repo = repoAt(t)
    const tree = repo.worktree('.claude/worktrees/feat-x', 'feat-x')
    const p = pc(t, tree.root)
    await p.prompt()
    await p.edit(tree.write('a.js'))
    await p.sent()
    repo.git('worktree', 'remove', '--force', tree.root)
    await p.stop()
    assert.deepEqual(Object.keys(p.lines()), ['feat-x'], '본 저장소의 줄을 만들지 않는다')
    assert.equal(p.lines()['feat-x'].dirty, false)
    await p.sent()
    p.session = 'S2'
    await p.start()
    assert.equal(p.items().length, 0, '한 번만 알린다')
  })

  test('rebase가 충돌로 멈춰 있는 동안의 Stop은 줄을 싣지 않고, 끝난 뒤의 Stop이 수정과 커밋을 싣는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    repo.git('checkout', '-q', '-b', 'fix/a')
    await p.edit(repo.write('base.js', '내 것\n'))
    repo.commit('내 커밋')
    await p.stop()
    await p.sent()
    repo.git('checkout', '-q', 'main')
    repo.write('base.js', '남의 것\n')
    repo.git('-c', 'user.email=other@example.com', 'commit', '-q', '-am', '남의 커밋')
    repo.git('checkout', '-q', 'fix/a')
    const before = p.store.lines()
    await p.prompt()
    repo.fail('rebase', '-q', 'main')
    repo.write('base.js', '둘 다\n')
    await p.edit(path.join(repo.root, 'base.js'))
    assert.equal(p.saved().activity, 'WORKING')
    await p.stop()
    assert.deepEqual(p.items().flatMap((i) => i.lines), [])
    assert.deepEqual(p.store.lines(), before)
    assert.ok(p.saved().turnAt)
    repo.git('add', '-A')
    repo.git('-c', 'core.editor=true', 'rebase', '--continue')
    repo.write('more.js')
    await p.prompt()
    await p.stop()
    const line = p.lines()['fix/a']
    assert.deepEqual([line.dirty, line.ownSha], [true, repo.git('rev-parse', 'HEAD')])
  })
})

describe('활동의 순서', { concurrency: 4 }, () => {
  test('늦게 끝난 앞 훅이 활동을 되돌리지 않는다', async (t) => {
    const p = pc(t, repoAt(t).root)
    await p.stop({}, 9000)
    await p.prompt(8000)
    assert.deepEqual([p.last().activity, p.last().activityAt], ['IDLE', 9000])
    assert.equal(p.saved().startedAt, 8000)
  })

  test('수정이 이어지면 작업 중의 시각이 올라간다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt(5000)
    const first = Date.now()
    await p.edit(repo.write('a.js'), {}, first)
    assert.equal(p.last().activityAt, first)
    const next = Date.now() + 1
    await p.edit(repo.write('a.js'), {}, next)
    assert.deepEqual([p.saved().activity, p.saved().activityAt], ['WORKING', next])
  })

  test('답 기다리는 중에 온 수정은 활동을 바꾸지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.ask()
    const asked = p.saved().activityAt
    await p.edit(repo.write('a.js'), { agent_id: 'a1', agent_type: 'general-purpose' })
    assert.deepEqual([p.last().activity, p.last().activityAt], ['ASKING', asked])
  })

  test('Stop보다 먼저 시작한 수정 훅은 쉬는 중을 되돌리지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    const file = repo.write('a.js')
    const editStarted = Date.now()
    await p.stop({}, editStarted + 5)
    await p.edit(file, {}, editStarted)
    assert.equal(p.last().activity, 'IDLE')
    assert.equal(p.lines().main.dirty, true)
  })
})

describe('새 토막', { concurrency: 4 }, () => {
  test('같은 턴에 커밋한 뒤 new_job·brainstorming이면 그 커밋이 새 신호 전의 줄 값으로 실린다', async (t) => {
    const openers = {
      new_job: (p) => p.report({ new_job: true }),
      brainstorming: (p) => p.skill('superpowers:brainstorming'),
    }
    for (const [name, open] of Object.entries(openers)) {
      await t.test(name, async (t) => {
        const repo = repoAt(t)
        const p = pc(t, repo.root)
        await p.prompt()
        await p.edit(repo.write('a.js'))
        const sha = repo.commit('앞일')
        await open(p)
        const [before, after] = p.items()
        assert.deepEqual([before.lines[0].ownSha, before.lines[0].dirty], [sha, false])
        assert.equal(before.session.newJobAt ?? before.session.interviewAt, undefined)
        assert.deepEqual(after.lines, before.lines)
      })
    }
  })

  test('옆 세션이 확인한 줄도 session은 고친 세션', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await p.stop()
    p.session = 'S2'
    await p.prompt()
    await p.stop()
    const mine = p.items().find((i) => i.session.id === 'S2')
    assert.equal(mine.lines[0].session, 'S1')
  })
})

describe('새 일을 알린 훅이 폴더를 보는 사이에 생긴 일', { concurrency: 4 }, () => {
  /**
   * a.js를 고쳐 `before`를 하고 새 일을 알린다. 그 훅이 보관함에 `nth`번째로 적기 직전에(0이면 훅이 끝난 뒤에) `work`를 한다.
   * 서버가 줄마다 차례로 보게 될 값과, 그 훅이 보관함에 적은 횟수를 준다.
   */
  async function story(t, { nth = 0, isOnline, before, work }) {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    const delivered = []
    const deliver = async () => {
      if (!isOnline) return
      delivered.push(...p.items())
      await p.sent()
    }
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await deliver()
    before(repo)
    await tick()

    const openedAt = Date.now()
    const during = async () => {
      await tick()
      await work(p, repo)
      await deliver()
    }
    let updates = 0
    p.through = {
      ...p.store,
      async update(change) {
        if (++updates === nth) {
          delete p.through
          await during()
        }
        return p.store.update(change)
      },
    }
    await p.tool(REPORT, { new_job: true, title: '새 일' }, {}, openedAt)
    delete p.through
    await deliver()
    if (!nth) await during()
    await p.stop()
    await deliver()

    const steps = (l) => (l.stepsTotal ? `${l.stepsDone}/${l.stepsTotal}` : '')
    const when = (at) => at && (at <= openedAt ? '신호 전' : '신호 뒤')
    const last = {}
    const seen = []
    for (const { session, lines } of isOnline ? delivered : p.items()) {
      for (const l of lines) {
        const value = [session.newJobAt ? '새 일' : '앞 토막', l.branch, l.dirty ? '남음' : '없음', when(l.editedAt), l.ownTitle, steps(l)].join(' ')
        if (last[l.branch] !== value) seen.push(value)
        last[l.branch] = value
      }
    }
    return { seen, updates }
  }

  const committed = (repo) => repo.commit('앞일')
  const cases = {
    '새 파일 수정': { links: [true, false], before: committed, work: (p, repo) => p.edit(repo.write('b.js')) },
    '커밋한 파일을 다시 수정': { before: committed, work: (p, repo) => p.edit(repo.write('a.js')) },
    '셸로 수정': { links: [true, false], before: committed, work: (p, repo) => repo.write('b.js') },
    '수정과 진행 수 보고': {
      before: committed,
      work: async (p, repo) => {
        await p.edit(repo.write('b.js'))
        await p.report({ steps_done: 1, steps_total: 2 })
      },
    },
    '새 브랜치를 만들어 수정': {
      before: committed,
      work: (p, repo) => {
        repo.git('checkout', '-q', '-b', 'next')
        return p.edit(repo.write('b.js'))
      },
    },
    '커밋 안 한 앞일을 들고 새 브랜치에서 수정': {
      links: [false],
      before: () => {},
      work: (p, repo) => {
        repo.git('checkout', '-q', '-b', 'next')
        return p.edit(repo.write('b.js'))
      },
    },
    '커밋 안 한 앞일 뒤의 수정': { before: () => {}, work: (p, repo) => p.edit(repo.write('b.js')) },
    '셸로 고쳐 커밋': {
      links: [true, false],
      before: committed,
      work: async (p, repo) => {
        await pause(1100) // 커밋의 시각은 초까지만 안다
        repo.write('b.js')
        repo.commit('뒷일')
      },
    },
    '앞일의 남은 파일을 커밋': {
      before: () => {},
      work: async (p, repo) => {
        await pause(1100)
        repo.commit('뒤늦은 커밋')
      },
    },
  }
  for (const [name, { links = [true], before, work }] of Object.entries(cases)) {
    for (const isOnline of links) {
      test(`${name}(${isOnline ? '이어짐' : '끊김'}): 떨어져서 왔을 때와 같다`, async (t) => {
        const apart = await story(t, { isOnline, before, work })
        assert.ok(apart.seen.length >= 2, apart.seen.join('\n'))
        for (let nth = 2; nth <= apart.updates; nth++) {
          const { seen } = await story(t, { nth, isOnline, before, work })
          assert.deepEqual(seen, apart.seen, `${nth}번째로 적기 직전`)
        }
      })
    }
  }

  test('새 일을 알린 훅이 폴더를 보다 죽어도 다음 수정 훅이 앞일의 값을 먼저 싣는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    const sha = repo.commit('앞일')
    await p.sent()
    await p.minuteLater()
    await tick()
    await p.dying(1, () => p.report({ new_job: true, title: '새 일' }))
    await tick()
    await p.edit(repo.write('b.js'))
    const values = p.items().filter((i) => i.session.newJobAt).flatMap((i) => i.lines).map((l) => [l.dirty, l.ownSha])
    assert.deepEqual(values, [[false, sha], [true, sha]])
  })

  for (const [name, edit] of [['도구로', (p, file) => p.hurried(() => p.edit(file))], ['셸로', () => {}]]) {
    test(`${name} 고친 채 아직 안 실린 앞일을 들고 새 브랜치로 옮겨도 앞 줄은 수정 없음으로 끝난다`, async (t) => {
      const repo = repoAt(t)
      const p = pc(t, repo.root)
      await p.prompt()
      await edit(p, repo.write('a.js'))
      await tick()
      await p.dying(1, () => p.report({ new_job: true }))
      await tick()
      repo.git('checkout', '-q', '-b', 'next')
      repo.write('b.js')
      await p.stop()
      assert.deepEqual(p.items()[0].lines.map((l) => [l.branch, l.dirty]), [['main', true]])
      assert.deepEqual([p.lines().main.dirty, p.lines().main.editedAt, p.lines().next.dirty], [false, undefined, true])
    })
  }

  test('신호가 온 지 오래된 폴더는 되짚지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    const now = Date.now()
    await p.prompt(now - 4 * LIMITS.hookMs)
    await p.edit(repo.write('a.js'), {}, now - 3 * LIMITS.hookMs)
    await p.hurried(() => p.tool(REPORT, { new_job: true }, {}, now - 2 * LIMITS.hookMs))
    await p.minuteLater()
    await p.hurried(() => p.edit(repo.write('a.js'), {}, now - 1.5 * LIMITS.hookMs))
    await p.edit(repo.write('a.js'), {}, now)
    const values = p.items().flatMap((i) => i.lines.map((l) => [Boolean(i.session.newJobAt), l.dirty, l.editedAt]))
    assert.deepEqual(values, [[false, true, now - 3 * LIMITS.hookMs], [true, true, now]])
  })

  test('늦게 적힌 앞 수정은 앞일의 것이다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    const file = repo.write('a.js')
    const early = hookStart()
    await tick()
    await p.dying(1, () => p.report({ new_job: true }))
    await tick()
    const second = repo.write('b.js')
    const late = hookStart()
    await p.edit(second, {}, late)
    await p.edit(file, {}, early)
    await p.stop()
    const [front] = p.items()
    assert.equal(front.session.newJobAt, undefined)
    assert.deepEqual(front.lines.map((l) => [l.editedAt, l.dirty]), [[early, true]])
    assert.equal(p.lines().main.editedAt, late)
  })

  test('신호보다 먼저 폴더를 보기 시작한 훅은 다시 본다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await p.sent()
    await tick()
    let updates = 0
    p.through = {
      ...p.store,
      async update(change) {
        if (++updates === 2) { // Stop이 폴더를 보고 적으려는데 커밋하고 새 일을 열어 고쳤다
          delete p.through
          repo.commit('앞일')
          await p.dying(1, () => p.report({ new_job: true }))
          await tick()
          await p.edit(repo.write('b.js'))
        }
        return p.store.update(change)
      },
    }
    await p.stop({}, Date.now())
    assert.ok(updates >= 2)
    const values = p.items().flatMap((i) => i.lines.map((l) => [Boolean(i.session.newJobAt), l.dirty, l.ownTitle]))
    assert.deepEqual(values, [[false, false, '앞일'], [true, true, '앞일']])
  })
})

describe('세션 신호의 레포', { concurrency: 4 }, () => {
  test('카탈로그에 없는 폴더에서 한 인터뷰는 첫 수정 때 그 레포로 간다', async (t) => {
    const wanted = repoAt(t, 'wanted')
    const outside = tempDir()
    t.after(() => remove(outside))
    const starts = {
      '저장소가 아닌 폴더': { cwd: () => outside },
      '원격을 셀 수 없는 저장소': { cwd: (t) => repoAt(t, 'local', null).root },
      '서버가 모르는 레포': { cwd: (t) => repoAt(t, 'unknown').root, unknown: repoHash(url('unknown')) },
    }
    for (const [name, { cwd, unknown }] of Object.entries(starts)) {
      await t.test(name, async (t) => {
        const p = pc(t, cwd(t))
        await p.prompt()
        await p.skill('superpowers:brainstorming')
        assert.equal(p.last().repo, unknown)
        if (unknown) await p.store.update(() => p.store.pause(unknown, Date.now() + HOUR))
        const { seq } = p.items().at(-1)
        await p.edit(wanted.write('a.js'))
        assert.equal(p.last().repo, repoHash(url('wanted')))
        assert.ok(p.items().at(-1).seq > seq)
        await p.report({ title: '끝' })
        assert.equal(p.last().repo, repoHash(url('wanted')), '뒤의 신호도 그 레포로 간다')
        await p.skill('superpowers:brainstorming')
        assert.equal(p.last().repo, unknown, '새 일은 다시 첫 수정을 기다린다')
      })
    }
  })

  describe('다른 저장소로 옮긴 뒤의 보고', { concurrency: 4 }, () => {
    /** a에서 고친 뒤 `cwd`로 옮겨 새 턴을 시작한 세션. */
    async function moved(t, cwd) {
      const a = repoAt(t, 'a')
      const p = pc(t, a.root)
      await p.prompt()
      await p.report({ title: 'a의 일' })
      await p.edit(a.write('x.js'))
      await p.stop()
      await p.sent()
      p.cwd = cwd
      await p.prompt()
      return { a, p }
    }

    test('물은 답으로 정하고, 묻기 전에는 앞 레포로 나가지 않는다', async (t) => {
      const b = repoAt(t, 'b')
      const { p } = await moved(t, b.root)
      await p.dying(1, () => p.report({ title: 'b의 일' }))
      assert.equal(p.last().reportTitle, 'b의 일')
      assert.equal(p.last().repo, undefined)
      await p.report({ title: 'b의 일' })
      assert.equal(p.last().repo, repoHash(url('b')))
    })

    test('묻기 전에 죽은 훅의 신호는 다음 수정이나 Stop이 물어서 보낸다', async (t) => {
      for (const next of ['edit', 'stop']) {
        await t.test(next, async (t) => {
          const b = repoAt(t, 'b')
          const { a, p } = await moved(t, b.root)
          await p.dying(1, () => p.report({ title: 'b의 일' }))
          assert.deepEqual(await (next === 'edit' ? p.edit(a.write('y.js')) : p.stop()), { send: true })
          assert.equal(p.last().repo, repoHash(url('b')), '현재 폴더가 고친 곳보다 먼저다')
        })
      }
    })

    test('보낸 뒤에야 서버가 모르는 레포라고 답했으면 다음 Stop이 마지막으로 고친 저장소로 바꾼다', async (t) => {
      const { p, a } = await moved(t, repoAt(t, 'unknown').root)
      await p.edit(a.write('y.js'))
      await p.report({ title: '그 일' })
      assert.equal(p.last().repo, repoHash(url('unknown')))
      await p.store.update(() => p.store.pause(repoHash(url('unknown')), Date.now() + HOUR))
      await p.stop()
      assert.equal(p.last().repo, repoHash(url('a')))
    })

    test('나중에 원격을 이었으면 다음 보고부터 그리로', async (t) => {
      const plain = repoAt(t, 'a')
      plain.git('remote', 'remove', 'origin')
      const p = pc(t, plain.root)
      await p.prompt()
      await p.report({ title: '원격 없음' })
      assert.equal(p.last().repo, undefined)
      plain.git('remote', 'add', 'origin', url('a'))
      await p.report({ title: '원격 있음' })
      assert.equal(p.last().repo, repoHash(url('a')))
    })

    test('원격이 없는 저장소로 옮겼으면 마지막으로 고친 저장소로', async (t) => {
      const { p } = await moved(t, repoAt(t, 'local', null).root)
      await p.report({ title: '그 일' })
      assert.equal(p.last().repo, repoHash(url('a')))
    })
  })

  describe('저장소 밖 폴더에서 연 세션', { concurrency: 4 }, () => {
    async function outside(t) {
      const cwd = tempDir()
      t.after(() => remove(cwd))
      const p = pc(t, cwd)
      await p.prompt()
      return p
    }

    test('고친 뒤에 알린 제목은 고친 저장소로 간다', async (t) => {
      const p = await outside(t)
      await p.edit(repoAt(t, 'a').write('x.js'))
      await p.edit(repoAt(t, 'b').write('x.js'))
      await p.report({ title: '끝난 일' })
      assert.equal(p.last().repo, repoHash(url('b')))
    })

    test('셸로 고친 것도 마지막으로 고친 저장소다', async (t) => {
      const p = await outside(t)
      const a = repoAt(t, 'a')
      const b = repoAt(t, 'b')
      await p.edit(b.write('x.js'))
      await p.edit(a.write('x.js'))
      const later = new Date(Date.now() + 1000)
      fs.utimesSync(b.write('y.js'), later, later)
      await pause(1100)
      await p.stop()
      await p.report({ title: '끝난 일' })
      assert.equal(p.last().repo, repoHash(url('b')))
    })

    test('신호 뒤 셸로만 고쳤어도 그 Stop에서 신호에 레포가 붙는다', async (t) => {
      const p = await outside(t)
      const a = repoAt(t, 'a')
      await p.edit(a.write('x.js'))
      await p.report({ title: '새 일', new_job: true })
      await p.stop()
      assert.equal(p.last().repo, undefined, '신호 앞에 고친 것으로는 붙이지 않는다')
      await p.prompt()
      await tick()
      a.write('y.js')
      await tick()
      await p.stop()
      assert.ok(p.items().filter((i) => i.session.newJobAt).every((i) => i.session.repo === repoHash(url('a'))))
      assert.equal(p.last().repo, repoHash(url('a')))
    })

    test('먼저 셸로 고친 것은 마지막으로 고친 줄을 바꾸지 않는다', async (t) => {
      const p = await outside(t)
      const a = repoAt(t, 'a')
      const b = repoAt(t, 'b')
      await p.edit(a.write('x.js'))
      a.write('y.js')
      await tick()
      await p.edit(b.write('x.js'))
      await p.stop()
      assert.equal(p.items().at(-1).lines.find((l) => l.repo === repoHash(url('a'))).dirty, true)
      await p.report({ title: '끝난 일' })
      assert.equal(p.last().repo, repoHash(url('b')))
    })

    test('저장소를 이미 아는 폴더에서 다음 일을 시작하면 들고 있던 앞 신호도 그리로 간다', async (t) => {
      const p = await outside(t)
      const away = p.cwd
      const a = repoAt(t, 'a')
      p.cwd = a.root
      await p.report({ design: true })
      await p.sent()
      p.cwd = away
      await p.report({ title: '들고 있을 일', new_job: true })
      assert.equal(p.last().repo, undefined)
      p.cwd = a.root
      await p.report({ title: '다음 일', new_job: true })
      assert.deepEqual(p.items().map((i) => i.session.repo), [repoHash(url('a')), repoHash(url('a'))])
    })

    test('새 일을 연 뒤에 고친 것이 없으면 첫 수정까지 들고 있는다', async (t) => {
      const p = await outside(t)
      await p.edit(repoAt(t, 'a').write('x.js'))
      await p.report({ title: '새 일', new_job: true })
      assert.equal(p.last().repo, undefined)
      await p.report({ design: true })
      assert.equal(p.last().repo, undefined, '앞일의 저장소로 가지 않는다')
      await p.edit(repoAt(t, 'b').write('x.js'))
      assert.equal(p.last().repo, repoHash(url('b')))
    })
  })

  test('원격을 셀 수 없는 저장소의 줄은 싣지 않는다', async (t) => {
    const repo = repoAt(t, 'local', null)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await p.stop()
    assert.deepEqual(p.items().flatMap((i) => i.lines), [])
  })
})

describe('세지 않는 파일', { concurrency: 4 }, () => {
  test('저장소 밖 파일은 무시', async (t) => {
    const p = pc(t, repoAt(t).root)
    const outside = tempDir()
    t.after(() => remove(outside))
    fs.writeFileSync(path.join(outside, 'a.js'), '')
    assert.deepEqual(await p.edit(path.join(outside, 'a.js')), { send: false })
    assert.deepEqual([p.store.lines(), p.items(), p.saved()], [[], [], null])
  })

  test('git이 무시하는 파일은 줄을 만들지 않는다', async (t) => {
    const repo = repoAt(t)
    repo.write('.gitignore', 'dist/\n')
    repo.commit('무시')
    const p = pc(t, repo.root)
    assert.deepEqual(await p.edit(repo.write('dist/a.js')), { send: false })
    assert.deepEqual(p.store.lines(), [])
  })

  test('대소문자가 다른 경로로 고쳐도 진짜 이름으로 적고 커밋하기 전까지 수정이 남아 있다', {
    skip: process.platform !== 'win32' && 'Windows의 파일 이름 규칙',
  }, async (t) => {
    const repo = repoAt(t)
    repo.write('src/Main.js')
    repo.commit('추가')
    const p = pc(t, repo.root)
    await p.prompt()
    repo.write('src/Main.js', '고침\n')
    await p.edit(path.join(repo.root, 'SRC', 'main.js'))
    assert.deepEqual(Object.keys(p.store.lines()[0].files), ['src/Main.js'])
    await p.stop()
    assert.equal(p.lines().main.dirty, true)
    repo.commit('커밋')
    await p.stop()
    assert.equal(p.lines().main.dirty, false)
  })
})

describe('하위 에이전트의 임시 폴더', { concurrency: 4 }, () => {
  const AGENT = { agent_id: 'a1', agent_type: 'general-purpose' }

  test('하위 에이전트의 임시 worktree 수정은 새 줄을 만들지 않고 세션 폴더 줄의 수정 시각만 올린다', async (t) => {
    const repo = repoAt(t)
    const temp = repo.worktree('.claude/worktrees/agent-0123456789abcdef0', 'worktree-agent-0123456789abcdef0')
    const p = pc(t, repo.root)
    await p.prompt()
    const now = Date.now()
    assert.deepEqual(await p.edit(temp.write('a.js'), { ...AGENT, cwd: temp.root }, now), { send: true })
    assert.deepEqual(Object.keys(p.lines()), ['main'])
    assert.deepEqual([p.lines().main.editedAt, p.lines().main.dirty, p.lines().main.session], [now, false, 'S1'])
    assert.deepEqual(p.store.lines().map((l) => l.files), [{}], '파일은 다른 폴더에 있다')
    assert.deepEqual(await p.edit(temp.write('a.js'), { ...AGENT, cwd: temp.root }), { send: false })
    assert.equal(p.store.lines().length, 1)
  })

  test('임시 폴더에서만 고친 턴 뒤 Stop을 해도 임시 브랜치의 줄은 없다', async (t) => {
    const repo = repoAt(t)
    const temp = repo.worktree('.claude/worktrees/wf_dc376c6e-a20-1', 'worktree-wf_dc376c6e-a20-1')
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(temp.write('a.js'), { ...AGENT, cwd: temp.root })
    await p.stop()
    assert.deepEqual(p.store.lines().map((l) => l.branch), ['main'])
    assert.deepEqual(p.saved().folders, [])
  })

  test('세션 폴더에서 임시 브랜치를 거쳐 가도 그 줄은 없다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    repo.git('checkout', '-q', '-b', 'worktree-agent-0123456789abcdef0')
    repo.write('a.js')
    repo.commit('고침')
    await p.stop()
    assert.deepEqual(p.store.lines(), [], '거기 있는 동안')
    repo.git('checkout', '-q', 'main')
    await p.stop()
    assert.deepEqual(p.store.lines(), [], '돌아온 뒤')
  })

  test('임시 브랜치를 병합한 뒤 Stop이면 세션 폴더의 줄에 내 커밋이 실린다', async (t) => {
    const repo = repoAt(t)
    const temp = repo.worktree('.claude/worktrees/agent-0123456789abcdef0', 'worktree-agent-0123456789abcdef0')
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(temp.write('a.js'), { ...AGENT, cwd: temp.root })
    temp.commit('하위 작업')
    repo.git('merge', '-q', '--no-edit', 'worktree-agent-0123456789abcdef0')
    await p.stop()
    assert.equal(p.lines().main.ownSha, repo.git('rev-parse', 'HEAD'))
    assert.deepEqual(Object.keys(p.lines()), ['main'])
  })

  test('본 저장소에서 연 세션이 다른 worktree를 고치면 임시 폴더의 수정은 그 worktree의 줄로 간다', async (t) => {
    const repo = repoAt(t)
    const feature = repo.worktree('.claude/worktrees/feat-x', 'feat-x')
    const temp = repo.worktree('.claude/worktrees/agent-0123456789abcdef0', 'worktree-agent-0123456789abcdef0')
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(feature.write('a.js'))
    const now = Date.now()
    await p.edit(temp.write('b.js'), { ...AGENT, cwd: temp.root }, now)
    assert.deepEqual(p.store.lines().map((l) => [l.branch, l.editedAt]), [['feat-x', now]])
  })

  test('저장소가 아닌 폴더에서 열고 아직 고친 것이 없으면 임시 폴더의 수정은 줄을 만들지 않는다', async (t) => {
    const repo = repoAt(t)
    const other = repoAt(t, 'other')
    const temp = repo.worktree('.claude/worktrees/agent-0123456789abcdef0', 'worktree-agent-0123456789abcdef0')
    for (const cwd of [path.dirname(repo.root), other.root]) {
      const p = pc(t, cwd)
      await p.prompt()
      const now = Date.now()
      assert.deepEqual(await p.edit(temp.write('a.js'), { ...AGENT, cwd: temp.root }, now), { send: false })
      assert.deepEqual(p.store.lines(), [])
      assert.equal(p.saved().activityAt, now, '활동만 올린다')
    }
  })

  test('worktree를 옮긴 뒤에는 옮긴 곳의 줄로 간다', async (t) => {
    const repo = repoAt(t)
    const feature = repo.worktree('.claude/worktrees/feat-x', 'feat-x')
    const temp = repo.worktree('.claude/worktrees/agent-0123456789abcdef0', 'worktree-agent-0123456789abcdef0')
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    p.cwd = feature.root
    await p.prompt()
    const now = Date.now()
    await p.edit(temp.write('b.js'), { ...AGENT, cwd: temp.root }, now)
    assert.equal(p.store.lines().find((l) => l.branch === 'feat-x').editedAt, now)
    assert.ok(p.store.lines().find((l) => l.branch === 'main').editedAt < now)
  })

  test('사람이 만든 worktree는 보통 폴더처럼 센다', async (t) => {
    const repo = repoAt(t)
    const feature = repo.worktree('.claude/worktrees/feat-x', 'feat-x')
    const p = pc(t, feature.root)
    await p.prompt()
    await p.edit(feature.write('a.js'), AGENT)
    assert.deepEqual([p.lines()['feat-x'].dirty, p.lines()['feat-x'].session], [true, 'S1'])
    assert.equal(p.saved().folders.length, 1)
  })
})

describe('겹친 훅과 모자란 시간', { concurrency: 4 }, () => {
  /** Stop이 폴더를 다 보고 적기 직전에 다른 훅의 일을 끼워 넣는다. `once`면 다시 볼 시간은 없다. */
  async function stopWhile(p, work, { once = false } = {}) {
    let updates = 0
    const store = {
      ...p.store,
      async update(change) {
        if (++updates === 2) await work()
        return p.store.update(change)
      },
    }
    const expired = () => once && updates >= 2
    await applyEvent(store, { session_id: 'S1', cwd: p.cwd, hook_event_name: 'Stop' }, Date.now(), { expired })
    assert.ok(updates >= 2)
  }

  test('git이 도는 사이에 다른 훅이 고친 파일은 남는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    repo.commit('고침')
    await stopWhile(p, async () => {
      await p.edit(repo.write('a.js')) // 커밋한 것을 다시
      await p.edit(repo.write('b.js'), {}, Date.now() - 3000) // 먼저 시작했지만 이제야 적은 훅
    })
    assert.deepEqual(Object.keys(p.store.lines()[0].files).sort(), ['a.js', 'b.js'])
    assert.equal(p.lines().main.dirty, true)
  })

  for (const once of [false, true]) {
    test(`먼저 본 것이 나중에 본 것을 덮지 않는다${once ? '(다시 볼 시간이 없어도)' : ''}`, async (t) => {
      const repo = repoAt(t)
      const p = pc(t, repo.root)
      await p.prompt()
      await p.edit(repo.write('a.js'))
      let sha
      await stopWhile(p, async () => {
        sha = repo.commit('고침')
        await p.stop()
        assert.equal(p.lines().main.ownSha, sha)
      }, { once })
      assert.deepEqual([p.lines().main.dirty, p.lines().main.ownSha], [false, sha])
      assert.deepEqual(p.store.lines()[0].files, {})
      assert.equal(p.saved().turnAt, null, '나중 Stop이 끝낸 턴을 다시 열지 않는다')
    })
  }

  test('시간이 모자라 못 본 폴더는 앞 값과 턴의 시작을 그대로 둔다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    await p.edit(repo.write('a.js'))
    await p.sent()
    const before = p.store.lines()
    repo.commit('고침')
    const event = { session_id: 'S1', cwd: repo.root, hook_event_name: 'Stop', background_tasks: [] }
    assert.deepEqual(await applyEvent(p.store, event, Date.now(), { expired: () => true }), { send: true })
    assert.deepEqual(p.store.lines(), before)
    assert.equal(p.last().activity, 'IDLE', '활동은 git 전에 적힌다')
    assert.ok(p.saved().turnAt)
    await p.stop()
    assert.ok(p.lines().main.ownSha)
  })

  test('시간이 모자라도 이미 센 커밋은 남고, 확인 시각은 올라가지 않는다', async (t) => {
    const repo = repoAt(t)
    const p = pc(t, repo.root)
    await p.prompt()
    repo.git('checkout', '-q', '-b', 'fix/a')
    repo.write('a.js')
    const sha = repo.commit('고침')
    repo.git('checkout', '-q', 'main')
    const expired = () => p.store.lines().length > 0
    await applyEvent(p.store, { session_id: 'S1', cwd: repo.root, hook_event_name: 'Stop' }, Date.now(), { expired })
    assert.deepEqual(p.store.lines().map((l) => [l.branch, l.counted[0].sha, l.checkedAt]), [['fix/a', sha, undefined]])
    assert.deepEqual(p.items().flatMap((i) => i.lines), [])
    await p.stop()
    assert.equal(p.lines()['fix/a'].ownSha, sha)
  })

  test('HEAD 파일로 브랜치를 알 수 없으면 git에 맡긴다', (t) => {
    const repo = repoAt(t)
    assert.equal(headBranch(repo.root), 'main')
    assert.equal(headBranch(repo.worktree('../tree', 'feat/x').root), 'feat/x')
    const head = path.join(repo.root, '.git', 'HEAD')
    for (const text of ['ref: refs/heads/.invalid\n', '0123456789abcdef0123456789abcdef01234567\n', '']) {
      fs.writeFileSync(head, text) // reftable, 브랜치에 있지 않음, 빈 파일
      assert.equal(headBranch(repo.root), null)
    }
  })
})
