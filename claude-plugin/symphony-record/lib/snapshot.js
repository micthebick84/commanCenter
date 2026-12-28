'use strict'
// 작업 폴더를 들여다본다. git은 여기서만 부르고, 본 것을 돌려줄 뿐 보관함에 적지 않는다.
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const { repoOf, isAgentBranch, toGitPath, dirtyOf, editedSince, repoHash } = require('./repo')
const { visitedBranches, ownCommits } = require('./commits')
const { isOpen, editedFiles } = require('./lines')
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
const rootOf = (folder) => (isFolder(folder) ? nearestRoot(realPath(folder)) : null)

/** 이 작업 폴더의 git 폴더. worktree면 `.git` 파일이 가리키는 곳이다. */
function gitDir(root) {
  const dir = path.join(root, '.git')
  if (!fs.statSync(dir).isFile()) return dir
  return path.resolve(root, /^gitdir: (.+?)\r?$/m.exec(fs.readFileSync(dir, 'utf8'))[1])
}

/** 한 저장소의 worktree들이 함께 쓰는 git 폴더. 작업 폴더가 없어져도 남는다. 모르면 null. */
function sharedDir(root) {
  try {
    const dir = gitDir(root)
    const file = path.join(dir, 'commondir')
    return realPath(fs.existsSync(file) ? path.resolve(dir, fs.readFileSync(file, 'utf8').trim()) : dir)
  } catch {
    return null
  }
}

/** `HEAD` 파일로 본 브랜치. 모르면 null이고, 그때는 git에 묻는다. */
function headBranch(root) {
  try {
    const branch = /^ref: refs\/heads\/(.+?)\r?$/m.exec(fs.readFileSync(path.join(gitDir(root), 'HEAD'), 'utf8'))?.[1]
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
  if (!found) return null
  const root = realPath(found.root)
  return { at, root, branch: found.branch, repo: repoHash(found.remoteUrl), shared: sharedDir(root) }
}

/** 두 작업 폴더가 한 저장소의 것인가. */
function sameRepository(a, b) {
  const [one, other] = [a, b].map(sharedDir)
  return one !== null && other !== null && folderKey(one) === folderKey(other)
}

/** 폴더가 없어진 것이 아니라, 있던 드라이브에 지금 닿지 않는 것일 수 있다. */
const isOutOfReach = (root, shared) => ![shared, path.dirname(root)].some((dir) => dir && fs.existsSync(dir))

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
 * - `editedFrom` 있으면 그 뒤에, `editedUntil` 전에 셸 명령으로 고친 파일도 찾는다
 * - `stepsFrom` 있으면 진행 기록도 읽는다. 이 폴더를 처음 보면 그 뒤에 바뀐 것만 이 일의 것이다
 * - `counted(branch, commits)` 브랜치 하나를 셀 때마다 부른다. 세는 일이 가장 오래 걸려 바로 적어 둔다
 *
 * `commits`는 거쳐 간 브랜치가 먼저, 지금 브랜치가 마지막이다.
 */
async function look(place, {
  lines, since, sessionStartedAt, branches = [], editedFrom, editedUntil = Infinity, stepsFrom, expired, counted,
}) {
  const { at, root, branch } = place
  if (expired()) return null
  const asked = performance.now()
  const visited = await visitedBranches(root, since, branch)
  if (performance.now() - asked >= LIMITS.gitTimeoutMs) return null // 시간 초과도 빈 목록으로 온다
  const open = lines.filter(isOpen).map((line) => line.branch)
  const others = new Set([...branches, ...open, ...visited].filter((name) => name !== branch && !isAgentBranch(name)))

  const found = editedFrom === undefined ? [] : await shellEdits(root, editedFrom)
  if (!found || expired()) return null
  const edits = found.filter(([, edited]) => edited < editedUntil)
  const known = editedFiles(lines)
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
  const steps = stepsFrom === undefined ? undefined : progressOf(root, ledgerSince(lines, stepsFrom))
  return { at, dirtyAt, checked, dirty: new Set(dirty), edits, commits, steps }
}

/** 이때 뒤에 바뀌지 않은 진행 기록은 지난 일의 것이다: 앞서 읽은 때, 읽은 적이 없으면 이 폴더에서 일을 시작한 때. */
function ledgerSince(lines, turnFrom) {
  const readAt = Math.max(0, ...lines.map((line) => line.ledgerAt ?? 0))
  return readAt || Math.min(turnFrom, ...lines.map((line) => line.createdAt ?? Infinity))
}

/**
 * 없어진 폴더의 열린 줄마다, 남은 저장소(`shared`)에 있는 그 브랜치의 기록에서 커밋을 센다. 저장소까지 없어졌으면
 * 앞에서 센 그대로다. 하나라도 알 수 없으면 null.
 */
async function lookBack(shared, { lines, since, sessionStartedAt, expired }) {
  const at = Date.now()
  const known = editedFiles(lines)
  const root = shared && path.basename(shared) === '.git' ? path.dirname(shared) : shared
  const commits = new Map()
  for (const { branch, counted } of lines.filter(isOpen)) {
    if (expired()) return null
    const own = root && isFolder(shared)
      ? await ownCommits({ root, branch, prev: counted, sessionStartedAt, hadDirtyFiles: known, dirtyCheckedAt: since })
      : { counted }
    if (!own) return null
    commits.set(branch, own.counted)
  }
  return { at, dirtyAt: Infinity, checked: new Set(known), dirty: new Set(), edits: [], commits }
}

module.exports = {
  folderKey, checkoutOf, nearestRoot, rootOf, headBranch, relativeTo, placeOf, sameRepository, isOutOfReach,
  look, lookBack,
}
