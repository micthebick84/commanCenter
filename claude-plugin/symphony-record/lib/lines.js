'use strict'
// 줄(폴더의 한 브랜치) 값을 셈하는 곳. git도 보관함도 부르지 않는다.
const { clean } = require('./mask')
const LIMITS = require('./limits')

const pick = (from, fields) => Object.fromEntries(fields.filter((f) => from[f] != null).map((f) => [f, from[f]]))

function wireLine(line) {
  const own = line.counted[0]
  return pick({
    ...line,
    dirty: Object.keys(line.files).length > 0,
    ownSha: own?.sha,
    ownAt: own?.at,
    ownTitle: own && clean(own.title, LIMITS.titleChars),
    stepsDone: line.steps?.done,
    stepsTotal: line.steps?.total,
    stepsAt: line.steps?.at,
  }, ['seq', 'repo', 'checkout', 'branch', 'session', 'editedAt', 'dirty', 'ownSha', 'ownAt', 'ownTitle',
    'stepsDone', 'stepsTotal', 'stepsAt'])
}

/** 보낼 것이 있고 서버가 받을 수 있는 줄. 틀린 줄 하나면 토막 전체가 버려진다. */
const isWorthSending = (line) =>
  Boolean(line.repo && (line.editedAt || line.counted.length || line.queuedAt)) &&
  Array.from(line.branch).length <= 255 &&
  (!line.counted.length || /^[0-9a-f]{40}$/.test(line.counted[0].sha))

const newLine = (checkout, { root, branch, repo, shared }) =>
  ({ checkout, branch, root, repo, shared, createdAt: Date.now(), files: {}, counted: [] })

const later = (a, b) => (a && b ? (b.at >= a.at ? b : a) : a ?? b)

/** 지금 브랜치거나 고친 파일이 남은 줄. 폴더를 볼 때마다 함께 본다. */
const isOpen = (line) => Boolean(line.head) || Object.keys(line.files).length > 0

/** 폴더의 줄들에서 Claude가 고친 파일. */
const editedFiles = (lines) => [...new Set(lines.flatMap((line) => Object.keys(line.files)))]

function addFiles(line, files) {
  const merged = { ...line.files }
  for (const [rel, at] of files) merged[rel] = Math.max(Object.hasOwn(merged, rel) ? merged[rel] : 0, at)
  const newest = Object.entries(merged).sort((a, b) => b[1] - a[1]).slice(0, LIMITS.editedFiles)
  line.files = Object.fromEntries(newest)
}

/**
 * 수정 하나를 적는다. `rel`이 없으면 시각만 올린다. 새 토막을 연 신호의 훅이 폴더를 보는 사이에 뒤의 수정이 먼저
 * 적히므로, 훅 하나가 돌 수 있는 동안은 덮인 값을 `recent`에 남긴다.
 */
function addEdit(line, { rel, at, session }) {
  const covered = [
    { at: line.editedAt ?? 0, session: line.session },
    { rel, at: rel && Object.hasOwn(line.files, rel) ? line.files[rel] : 0 },
    { rel, at, session },
  ].filter((edit) => edit.at || edit.session)
  line.recent = [...(line.recent ?? []), ...covered.map((edit) => ({ ...edit, until: at }))]
    .filter((edit) => Math.abs(at - edit.until) < LIMITS.hookMs)
  if (rel) addFiles(line, [[rel, at]])
  if (at >= (line.editedAt ?? 0)) Object.assign(line, { editedAt: at, session })
}

/** 폴더의 앞 확인 시각. 시계가 뒤로 간 뒤의 앞날 값은 믿지 않는다. */
const checkedAt = (lines) =>
  lines.reduce((max, { checkedAt: at }) => (at > max && at <= Date.now() ? at : max), 0)

/** 아직 커밋 안 된 파일인가. git이 도는 사이 다른 훅이 고친 파일은 남아 있는 것으로 둔다. */
const isRemaining = (rel, at, seen) => seen.dirty.has(rel) || !seen.checked.has(rel) || at >= seen.dirtyAt

const remaining = (line, seen) => Object.entries(line.files).filter(([rel, at]) => isRemaining(rel, at, seen))

/** 폴더에서 본 것(`seen`)을 저장된 줄에 합쳐, 바뀐 줄을 보낼 순서로 돌려준다. */
function merge(stored, seen, checkout, place, session) {
  const lines = new Map(stored.map((line) => [line.branch, line]))
  const here = lines.get(place.branch) ?? newLine(checkout, place)
  // 남아 있던 수정이 커밋됐거나 버려졌다. 처음 보는 브랜치에 그것을 커밋한 것은 그 수정을 한 세션의 일이다
  const [settled] = stored.filter((line) => remaining(line, seen).length < Object.keys(line.files).length)
    .sort((a, b) => (b.editedAt ?? 0) - (a.editedAt ?? 0))
  here.files = Object.fromEntries(remaining(here, seen))

  for (const left of stored) {
    const carried = left === here || !seen.commits.has(left.branch) ? [] : remaining(left, seen)
    if (!carried.length) continue
    // 고친 파일을 들고 브랜치를 옮겼다. 앞 줄에 시각이 남으면 카드가 둘이 된다
    addFiles(here, carried)
    if (left.editedAt > (here.editedAt ?? 0)) Object.assign(here, { editedAt: left.editedAt, session: left.session })
    here.steps = later(here.steps, left.steps)
    delete left.editedAt
    delete left.steps
    if (session.line?.checkout === checkout && session.line.branch === left.branch) session.line.branch = here.branch
  }

  // 수정 훅이 이미 본 파일은 줄의 시각이 파일의 시각보다 늦다
  const fresh = seen.edits.filter(([rel, at]) =>
    seen.dirty.has(rel) && (!Object.hasOwn(here.files, rel) || at > (here.editedAt ?? 0)))
  if (fresh.length) {
    addFiles(here, fresh)
    const at = Math.max(...fresh.map(([, edited]) => edited))
    Object.assign(here, { editedAt: Math.max(here.editedAt ?? 0, at), session: session.id })
    if (at >= (session.line?.at ?? 0)) session.line = { checkout, branch: here.branch, repo: place.repo, at }
    if (!session.folders.includes(place.root)) session.folders.push(place.root)
  }
  here.steps = later(here.steps, seen.steps)

  const changed = []
  for (const [branch, counted] of seen.commits) {
    const line = branch === here.branch ? here : lines.get(branch) ?? newLine(checkout, { ...place, branch })
    if (!lines.has(branch) && !line.editedAt && !counted.length) continue // 구경만 했거나 질문만 했다
    if (line !== here) line.files = {}
    Object.assign(line, {
      counted, root: place.root, repo: place.repo, shared: place.shared, checkedAt: seen.at, head: line === here,
    })
    if (seen.steps !== undefined) line.ledgerAt = seen.at
    line.session ??= settled?.session ?? session.id
    changed.push(line)
  }
  return changed
}

/** 폴더가 없어졌다. 열려 있던 줄에 마지막으로 본 뒤의 커밋을 적고 닫는다. */
function close(stored, seen) {
  const open = stored.filter((line) => seen.commits.has(line.branch))
  for (const line of open) {
    const files = Object.fromEntries(remaining(line, seen))
    const counted = seen.commits.get(line.branch)
    Object.assign(line, { files, counted, checkedAt: seen.at, head: false })
    if (!line.queuedAt && !counted.length && !Object.keys(files).length) delete line.editedAt // 아무도 모르는 채 없어진 수정
  }
  return open
}

/**
 * 저장된 줄과 본 것을 신호가 온 때(`at`)의 것으로 되돌린다: 그 뒤의 수정·커밋·진행 수를 뺀다. 신호 뒤에 다시 고쳤거나
 * 커밋한 파일이 그때 커밋돼 있었는지는 지금의 git이 답하지 못한다. 고친 뒤 신호 전에 한 내 커밋이 있으면 그렇다고 본다.
 */
function until(at, stored, seen) {
  const newest = (edits) => edits.reduce((a, b) => (b.at >= a.at ? b : a), { at: 0 })
  const commits = new Map([...seen.commits].map(([branch, counted]) => [branch, counted.filter((c) => c.at <= at)]))
  const committed = [...commits.values()].flat()
  const isMoved = [...seen.commits.values()].flat().length > committed.length
  const edits = seen.edits.filter(([rel, edited]) => edited <= at && !stored.some((line) => line.files[rel] > at))
  const dirty = new Set(edits.map(([rel]) => rel).filter((rel) => seen.dirty.has(rel)))

  const lines = stored.map((line) => {
    const before = (line.recent ?? []).filter((edit) => edit.at <= at)
    const files = {}
    for (const [rel, last] of Object.entries(line.files)) {
      const edited = last > at ? newest(before.filter((edit) => edit.rel === rel)).at : last
      if (!edited) continue
      files[rel] = edited
      const isLeft = last <= at && isRemaining(rel, last, seen)
      const isUnknown = last > at || isMoved
      const wasCommitted = () => committed.some((c) => c.at >= Math.floor(edited / 1000) * 1000) // 커밋의 시각은 초까지만 안다
      if (isLeft || (isUnknown && !wasCommitted())) dirty.add(rel)
    }
    const edit = line.editedAt > at ? newest(before.filter((e) => e.session)) : { at: line.editedAt, session: line.session }
    return {
      ...line, files, editedAt: edit.at || undefined, session: edit.session,
      steps: line.steps?.at > at ? undefined : line.steps, counted: line.counted.filter((c) => c.at <= at),
    }
  })
  const steps = seen.steps?.at > at ? null : seen.steps
  return [lines, { ...seen, commits, edits, steps, dirty, checked: new Set(editedFiles(lines)), dirtyAt: Infinity }]
}

module.exports = {
  pick, newLine, later, isOpen, editedFiles, addEdit, checkedAt, merge, close, until, isWorthSending, wireLine,
}
