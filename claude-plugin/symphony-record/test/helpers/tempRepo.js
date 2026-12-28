'use strict'
// 시험용 임시 git 저장소. 이 파일도 `node --test`가 실행하므로 불러오는 것만으로는 아무 일도 하지 않는다.
const { execFileSync } = require('node:child_process')
const fs = require('node:fs')
const os = require('node:os')
const path = require('node:path')

/** 2023-11-14T22:13:20Z. git 명령마다 10초씩 흐른다. */
const START = 1_700_000_000

function tempDir() {
  // realpath.native: Windows 러너의 짧은 이름(RUNNER~1)을 git이 내는 긴 이름과 맞춘다.
  return fs.realpathSync.native(fs.mkdtempSync(path.join(os.tmpdir(), 'swr-')))
}

function remove(dir) {
  fs.rmSync(dir, { recursive: true, force: true, maxRetries: 5, retryDelay: 100 })
}

/** 이 PC의 git 설정이 시험에 끼지 않게 process.env를 바꾼다. 시험 대상 코드도 이 환경을 물려받는다. */
function isolate() {
  const dir = tempDir()
  const config = path.join(dir, 'gitconfig')
  // 시험의 시각이 옛날이라 git의 자동 정비가 돌면 reflog 줄이 만료돼 사라진다.
  fs.writeFileSync(config, '[gc]\n\tauto = 0\n[maintenance]\n\tauto = false\n')
  Object.assign(process.env, {
    GIT_CONFIG_GLOBAL: config,
    GIT_CONFIG_NOSYSTEM: '1',
    GIT_CEILING_DIRECTORIES: path.dirname(dir),
    GIT_AUTHOR_NAME: 'tester',
    GIT_AUTHOR_EMAIL: 'tester@example.com',
    GIT_COMMITTER_NAME: 'tester',
    GIT_COMMITTER_EMAIL: 'tester@example.com',
  })
  return () => remove(dir)
}

function open(root, clock) {
  const repo = {
    root,
    /** 다음 git 명령의 기록 시각(ms). */
    now: () => (clock.seconds + 10) * 1000,
    git(...args) {
      clock.seconds += 10
      const date = `${clock.seconds} +0000`
      return execFileSync('git', ['-c', 'core.longpaths=true', ...args], {
        cwd: repo.root,
        env: { ...process.env, GIT_AUTHOR_DATE: date, GIT_COMMITTER_DATE: date, GIT_EDITOR: 'true' },
        encoding: 'utf8',
        stdio: ['ignore', 'pipe', 'pipe'],
      }).trim()
    },
    /** 충돌처럼 실패를 바라는 명령. */
    fail(...args) {
      try {
        repo.git(...args)
      } catch {
        return
      }
      throw new Error(`실패해야 하는 명령이 성공했다: git ${args.join(' ')}`)
    },
    write(rel, content = `${rel} ${(clock.seconds += 1)}\n`) {
      const file = path.join(repo.root, rel)
      fs.mkdirSync(path.dirname(file), { recursive: true })
      fs.writeFileSync(file, content)
      return file
    },
    /** 파일을 고치고 커밋해 번호를 준다. */
    commit(message, ...files) {
      for (const file of files.length ? files : [`${message}.js`]) repo.write(file)
      repo.git('add', '-A')
      repo.git('commit', '-q', '-m', message)
      return repo.head()
    },
    head: (rev = 'HEAD') => repo.git('rev-parse', rev),
    at: (dir) => open(dir, clock),
    cleanup: () => remove(root),
  }
  return repo
}

/** `main` 브랜치의 빈 저장소. */
function emptyRepo(name) {
  const base = tempDir()
  const root = name ? path.join(base, name) : base
  fs.mkdirSync(root, { recursive: true })
  const repo = open(root, { seconds: START })
  repo.git('init', '-q', '-b', 'main')
  repo.cleanup = () => remove(base)
  return repo
}

/** 첫 커밋 하나가 있는 저장소. */
function tempRepo(name) {
  const repo = emptyRepo(name)
  repo.commit('base', 'base.js')
  return repo
}

module.exports = { START, tempDir, remove, isolate, emptyRepo, tempRepo }
