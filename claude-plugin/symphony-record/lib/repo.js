'use strict'
// 어느 저장소·브랜치인지, 어떤 파일이 아직 커밋 안 됐는지, 그리고 서버에 보내는 레포 표시.
const crypto = require('node:crypto')
const fs = require('node:fs')
const path = require('node:path')
const { git } = require('./git')
const LIMITS = require('./limits')

const firstLine = (out) => out.split('\n')[0].replace(/\r$/, '')

function isDirectory(p) {
  try {
    return fs.statSync(p).isDirectory()
  } catch {
    return false
  }
}

async function remoteUrlOf(root) {
  const list = await git(root, ['remote'])
  if (!list || list.code !== 0) return null
  const names = list.out.split('\n').map((n) => n.replace(/\r$/, '')).filter(Boolean)
  const name = names.includes('origin') ? 'origin' : names.length === 1 ? names[0] : null
  if (name === null) return null
  const url = await git(root, ['remote', 'get-url', name])
  return url && url.code === 0 ? firstLine(url.out) : null
}

/** 파일이나 폴더가 속한 저장소. 아직 없는 경로는 있는 윗폴더에서 찾는다. */
async function repoOf(anyPath) {
  let dir = path.resolve(anyPath)
  while (!isDirectory(dir)) {
    const parent = path.dirname(dir)
    if (parent === dir) return null
    dir = parent
  }
  const top = await git(dir, ['rev-parse', '--show-toplevel'])
  if (!top || top.code !== 0) return null
  const root = path.resolve(firstLine(top.out))
  const head = await git(root, ['symbolic-ref', '-q', 'HEAD'])
  if (!head) return null
  const ref = head.code === 0 ? firstLine(head.out) : ''
  const branch = ref.startsWith('refs/heads/') ? ref.slice('refs/heads/'.length) : null
  return { root, branch, remoteUrl: await remoteUrlOf(root) }
}

const AGENT_BRANCH = /^worktree-(agent-[0-9a-f]+|wf_[0-9a-f-]+)$/
const AGENT_FOLDER = /(^|[\\/])\.claude[\\/]worktrees[\\/](agent-[0-9a-f]+|wf_[0-9a-f-]+)[\\/]*$/

/** 하위 에이전트가 쓰는 임시 브랜치·worktree 이름. */
const isAgentBranch = (name) => typeof name === 'string' && AGENT_BRANCH.test(name)
const isAgentFolder = (root) => typeof root === 'string' && AGENT_FOLDER.test(root)

/** 문서만 고친 일은 카드가 되지 않는다. `relPath`는 저장소 루트 기준, `/` 구분. */
const isProductFile = (relPath) => !relPath.startsWith('docs/') && !/\.md$/i.test(relPath)

async function isIgnored(root, relPath) {
  const result = await git(root, ['check-ignore', '-q', '--', relPath])
  return result !== null && result.code === 0
}

/** `status`에 나온 경로들. git이 실패하면 null. */
async function statusPaths(root, pathspecs) {
  // --no-renames: 옛 이름과 새 이름이 따로 나온다. -uall: 새 폴더 안의 파일까지, 사용자 설정보다 앞선다.
  const args = ['status', '--porcelain', '-z', '--no-renames', '-uall']
  const result = await git(root, pathspecs ? ['--literal-pathspecs', ...args, '--', ...pathspecs] : args)
  if (!result || result.code !== 0) return null
  return result.out.split('\0').filter(Boolean).map((entry) => entry.slice(3))
}

/** Windows 명령줄 상한(32,767자)을 넘지 않게 나눈다. */
function chunks(paths) {
  const out = []
  let length = Infinity
  for (const p of paths) {
    if (length + p.length + 3 > 20000) {
      out.push([])
      length = 0
    }
    out[out.length - 1].push(p)
    length += p.length + 3
  }
  return out
}

/** git이 쓰는 `/` 구분 경로. */
const toGitPath = (p) => (process.platform === 'win32' ? p.replace(/\\/g, '/') : p)

/** `relPaths` 가운데 아직 커밋되지 않은 것. 하나라도 알 수 없으면 null. */
async function dirtyOf(root, relPaths) {
  const dirty = new Set()
  for (const chunk of chunks(relPaths.map(toGitPath))) {
    const found = await statusPaths(root, chunk)
    if (!found) return null
    for (const p of found) dirty.add(p)
  }
  return relPaths.filter((p) => dirty.has(toGitPath(p)))
}

/**
 * 셸 명령으로 고친 파일은 수정 훅에 안 잡힌다. 커밋 안 된 제품 파일 가운데 `sinceMs`(초로 내림) 뒤에 고친 것을
 * 늦게 고친 것부터 준다.
 */
async function editedSince(root, sinceMs) {
  const found = await statusPaths(root)
  if (!found) return null
  const since = Math.floor(sinceMs / 1000)
  const edited = []
  for (const p of found.filter(isProductFile)) {
    try {
      const stat = fs.lstatSync(path.join(root, p))
      if (stat.isFile() && Math.floor(stat.mtimeMs / 1000) >= since) edited.push({ p, at: Math.floor(stat.mtimeMs) })
    } catch {
      // 지운 파일은 고친 시각이 없다
    }
  }
  edited.sort((a, b) => b.at - a.at)
  const paths = edited.slice(0, LIMITS.editedFiles).map((e) => e.p)
  return { paths, at: paths.length ? Math.min(edited[0].at, Date.now()) : 0 }
}

// 아래 줄이기 규칙은 API의 RepoKeys와 같아야 한다(contract/repo-hash.json).
// Java strip()이 떼는 공백만 뗀다 — trim()과 달리 U+00A0·U+FEFF는 남는다.
const EDGE = '[\\t\\n\\x0B\\f\\r\\x1C-\\x20\\u1680\\u2000-\\u2006\\u2008-\\u200A\\u2028\\u2029\\u205F\\u3000]+'
const STRIP = new RegExp(`^${EDGE}|${EDGE}$`, 'g')
const URL_FORM = /^(?:https?|ssh|git):\/\/(?:[^/]*@)?([a-z0-9._-]+)(?::[0-9]*)?(\/.*)$/
const SCP_FORM = /^(?:[^/:\\]*@)?([a-z0-9._-]{2,}):(.*)$/
const PATH_CHARS = /^(?:(?![?#\\])[!-~])+$/

const trimSlashes = (p) => p.replace(/^\/+/, '').replace(/(?<!\/)\/+$/, '')

/** 원격 주소를 `호스트/경로`로 줄인다. 셀 수 없는 주소는 null. */
function normalize(url) {
  if (typeof url !== 'string') return null
  const s = url.replace(STRIP, '').toLowerCase()
  const m = (s.includes('://') ? URL_FORM : SCP_FORM).exec(s)
  if (!m) return null
  let p = trimSlashes(m[2])
  if (p.endsWith('.git')) p = trimSlashes(p.slice(0, -'.git'.length))
  return PATH_CHARS.test(p) ? `${m[1]}/${p}` : null
}

function repoHash(url) {
  const key = normalize(url)
  return key === null ? null : crypto.createHash('sha256').update(key, 'utf8').digest('hex')
}

module.exports = {
  repoOf, isAgentBranch, isAgentFolder, isProductFile, isIgnored, toGitPath, dirtyOf, editedSince, normalize, repoHash,
}
