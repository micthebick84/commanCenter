'use strict'
// superpowers 문서에서 읽는 것: 스펙·계획의 제목과 진행 기록의 진행 수. git도 보관함도 쓰지 않는다.
const fs = require('node:fs')
const path = require('node:path')
const { clean } = require('./mask')
const LIMITS = require('./limits')

/** 아래 정규식은 공백이 길게 이어진 줄에서 길이의 제곱으로 느려진다. 훅의 시간 제한은 도는 정규식을 끊지 못한다. */
const LINE_CHARS = 1000

/** 제목 끝의 문서 종류. 앞이 붙어 있으면(`재설계`) 제목의 일부다. */
const KIND = /(?:^|[\s—–:·(-]+)(?:Implementation Plan|설계|구현 계획)\)?\s*$/i

function read(file) {
  try {
    return fs.readFileSync(file, 'utf8')
  } catch {
    return null
  }
}

/** 스펙·계획 문서의 제목. 없으면 null. */
function titleOf(file) {
  const heading = /^# +(.*)$/m.exec(read(file) ?? '')
  return heading && clean(heading[1].slice(0, LINE_CHARS).replace(KIND, ''), LIMITS.titleChars)
}

/** 가장 최근에 바뀐 진행 기록. */
function latestLedger(root) {
  const base = path.join(root, '.superpowers', 'sdd')
  let names
  try {
    names = fs.readdirSync(base)
  } catch {
    return null
  }
  let latest = null
  for (const name of names) {
    const file = path.join(base, name, 'progress.md')
    try {
      const at = Math.floor(fs.statSync(file).mtimeMs)
      if (!latest || at > latest.at) latest = { file, at }
    } catch {
      // 진행 기록이 없는 폴더
    }
  }
  return latest
}

/** `{ done, total, at }`. 진행 기록이나 그 계획 문서가 없거나, `since` 뒤에 바뀌지 않은 지난 일의 기록이면 null. */
function progressOf(root, since) {
  const ledger = latestLedger(root)
  const text = ledger?.at >= since ? read(ledger.file) : null
  const plan = text && /plan:\s*`?([^`\r\n]+?)`?\s*$/.exec(text.split('\n')[0].slice(0, LINE_CHARS))
  const tasks = plan && (read(path.resolve(root, plan[1])) ?? '').match(/^### Task \d+/gm)
  if (!tasks || tasks.length > 999) return null
  const done = new Set(Array.from(text.matchAll(/^(?:[-*] +)?Task (\d+): complete/gm), (m) => m[1]))
  return { done: Math.min(done.size, tasks.length), total: tasks.length, at: ledger.at }
}

module.exports = { titleOf, progressOf }
