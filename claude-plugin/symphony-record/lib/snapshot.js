'use strict'
// 작업 폴더를 들여다본다. git은 여기서만 부르고, 본 것을 돌려줄 뿐 보관함에 적지 않는다.
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const { git } = require('./git')
const { repoOf, isAgentBranch, toGitPath, dirtyOf, editedSince, repoHash } = require('./repo')
const { visitedBranches, ownCommits } = require('./commits')
const { progressOf } = require('./plans')
const LIMITS = require('./limits')

function isFolder(p) {
  try {
    return fs.statSync(p).isDirectory()
  } catch {
    return false
  }
}

function realPath(p) {
  try {
    return fs.realpathSync.native(p)
  } catch {
    return path.resolve(p) // 없어진 폴더
  }
}

/** 같은 폴더면 적는 법(구분 기호·대소문자·링크)이 달라도 같은 글자. */
const folderKey = (p) => (process.platform === 'win32' ? realPath(p).toLowerCase() : realPath(p))

/** 서버에 보내는 폴더 표시. 이 PC의 임의값과 함께 해시해서 경로를 되돌릴 수 없다. */
const checkoutOf = (secret, root) =>
  crypto.createHash('sha256').update(`${secret}\0${folderKey(root)}`, 'utf8').digest('hex').slice(0, 32)

/** `.git`이 있는 가장 가까운 윗폴더. git을 부르지 않는다. */
function nearestRoot(folder) {
  for (let dir = path.resolve(folder); ; dir = path.dirname(dir)) {
    if (fs.existsSync(path.join(dir, '.git'))) return dir
    if (path.dirname(dir) === dir) return null
  }
}

/** 지금 있는 폴더의 저장소 루트. 없어졌거나 저장소가 아니면 null — 없어진 worktree가 본 저장소로 보이면 안 된다. */
const rootOf = (folder) => (isFolder(folder) ? nearestRoot(folder) : null)

/** `HEAD` 파일로 본 브랜치. 모르면 null이고, 그때는 git에 묻는다. */
function headBranch(root) {
  try {
    let dir = path.join(root, '.git')
    if (fs.statSync(dir).isFile()) dir = path.resolve(root, /^gitdir: (.+?)\r?$/m.exec(fs.readFileSync(dir, 'utf8'))[1])
    const branch = /^ref: refs\/heads\/(.+?)\r?$/m.exec(fs.readFileSync(path.join(dir, 'HEAD'), 'utf8'))?.[1]
    return branch === undefined || branch === '.invalid' ? null : branch // reftable은 .invalid라고만 적어 둔다
  } catch {
    return null
  }
}

/**
 * 루트 기준 상대 경로. Windows에서는 대소문자가 다른 경로로도 파일이 고쳐지는데 git은 글자까지 같아야 알아본다 —
 * 대소문자만 다르면 진짜 이름을 쓴다.
 */
function relativeTo(root, file) {
  const given = toGitPath(path.relative(root, file))
  const real = toGitPath(path.relative(realPath(root), realPath(file)))
  return real.toLowerCase() === given.toLowerCase() ? real : given
}

/** 지금 브랜치. `at`은 git에 묻기 시작한 때다. 저장소가 아니거나 git이 답하지 못하면 null. */
async function placeOf(folder) {
  const at = Date.now()
  const found = await repoOf(folder)
  return found && { at, root: realPath(found.root), branch: found.branch, repo: repoHash(found.remoteUrl) }
}

async function commonDir(root) {
  const result = await git(root, ['rev-parse', '--git-common-dir'])
  return result && result.code === 0 ? folderKey(path.resolve(root, result.out.replace(/\r?\n$/, ''))) : null
}

/** 두 작업 폴더가 한 저장소의 것인가. */
async function sameRepository(a, b) {
  const dir = await commonDir(a)
  return dir !== null && dir === (await commonDir(b))
}

/** 셸 명령으로 고친 파일과 그 시각. git이 실패하면 null. */
async function shellEdits(root, since) {
  const found = await editedSince(root, since)
  if (!found) return null
  const edits = []
  for (const rel of found.paths) {
    try {
      edits.push([rel, Math.min(Math.floor(fs.lstatSync(path.join(root, rel)).mtimeMs), Date.now())])
    } catch {
      // 그사이 지웠다
    }
  }
  return edits
}

/**
 * 폴더 하나를 끝까지 본다. 하나라도 알 수 없거나 시간이 다 됐으면 null이고, 그때는 앞 값을 그대로 두어야 한다.
 * - `place` 지금 브랜치(`placeOf`), `lines` 이 폴더의 저장된 줄, `since` 앞 확인 시각
 * - `branches` 거쳐 간 기록이 없어도 볼 브랜치
 * - `editedFrom` 있으면 그 뒤에 셸 명령으로 고친 파일도 찾는다
 * - `counted(branch, commits)` 브랜치 하나를 셀 때마다 부른다. 세는 일이 가장 오래 걸려 바로 적어 둔다
 *
 * `commits`는 거쳐 간 브랜치가 먼저, 지금 브랜치가 마지막이다.
 */
async function look(place, { lines, since, sessionStartedAt, branches = [], editedFrom, steps = false, expired, counted }) {
  const { root, branch } = place
  if (expired()) return null
  const asked = performance.now()
  const visited = await visitedBranches(root, since, branch)
  if (performance.now() - asked >= LIMITS.gitTimeoutMs) return null // 시간 초과도 빈 목록으로 온다
  const left = lines.filter((line) => line.head).map((line) => line.branch)
  const others = new Set([...branches, ...left, ...visited].filter((name) => name !== branch && !isAgentBranch(name)))

  const edits = editedFrom === undefined ? [] : await shellEdits(root, editedFrom)
  if (!edits || expired()) return null
  const known = [...new Set(lines.flatMap((line) => Object.keys(line.files)))]
  const checked = new Set([...known, ...edits.map(([rel]) => rel)])
  const dirtyAt = Date.now()
  const dirty = await dirtyOf(root, [...checked])
  if (!dirty) return null

  const commits = new Map()
  for (const name of [...others, branch]) {
    if (expired()) return null
    const prev = lines.find((line) => line.branch === name)?.counted
    const own = await ownCommits({
      root, branch: name, prev, sessionStartedAt, hadDirtyFiles: known, dirtyCheckedAt: since,
    })
    if (!own) return null
    if (own.counted.some((c, i) => c.sha !== prev?.[i]?.sha)) await counted(name, own.counted)
    commits.set(name, own.counted)
  }
  const now = headBranch(root)
  if (now !== null && now !== branch) return null // 보는 사이에 브랜치를 바꿨다
  return { dirtyAt, checked, dirty: new Set(dirty), edits, commits, steps: steps ? progressOf(root) : null }
}

module.exports = {
  folderKey, checkoutOf, nearestRoot, rootOf, headBranch, relativeTo, placeOf, sameRepository, look,
}
