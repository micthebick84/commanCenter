'use strict'
// PC 밖으로 나가는 글을 가리고, 공백을 정리하고, 코드포인트 수로 자른다.
// API의 WorkRecordMasker(와 공용 SecretMasks)와 같은 순서·같은 뜻이어야 한다 — contract/secret-mask.json.

// 공백으로 보는 글자. 언어마다 \s가 달라 직접 적는다. 'u' 깃발이 있어야 대리 문자 범위가 짝 없는 것만 뜻한다.
const SPACE = '\\x00-\\x20\\x7F-\\x9F\\u00A0\\u1680\\u2000-\\u200A\\u2028\\u2029\\u202F\\u205F\\u3000\\uFEFF\\uD800-\\uDFFF'

// URL의 `이름:비밀@`. 여기의 공백은 Java의 \s다(JavaScript의 \s보다 좁다).
const CREDENTIALS = /(?<=:\/\/)[^/@ \t\n\x0B\f\r:]+:[^/@ \t\n\x0B\f\r]+@/g
const BARE_TOKENS = /ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|glpat-[A-Za-z0-9_-]{16,}|sk-ant-[A-Za-z0-9_-]{16,}/g
const URL_USER = new RegExp(`(?<=://)[^/?#${SPACE}]+@`, 'gu')
const DEVICE_TOKEN = /swr_[A-Za-z0-9_-]{20,}/g

// 'i' 깃발은 'u'와 함께면 U+017F를 s로, U+212A를 k로 본다. Java는 ASCII만 무시하므로 글자를 펼쳐 적는다.
const anyCase = (pattern) => pattern.replace(/[a-z]/g, (c) => `[${c}${c.toUpperCase()}]`)
const KEYS = anyCase('password|passwd|pwd|secret[_-]?key|secret|token|api[_-]?key|access[_-]?key') + '|비밀번호|패스워드|암호'
// 1번 묶음은 키와 구분 기호, 그 뒤가 값(따옴표 안 전체 또는 다음 공백까지).
const ASSIGNMENT = new RegExp(
  `((?:${KEYS})["']?[${SPACE}]*(?:[:=：]+>?)[${SPACE}]*)(?:"[^"\\r\\n]*"|'[^'\\r\\n]*'|[^${SPACE}]+)`, 'gu')
const SPACES = new RegExp(`[${SPACE}]+`, 'gu')

/** PC가 가린 글을 API가 한 번 더 가리므로, 이미 `***`로 시작하는 값은 두고 그 뒤를 이어서 살핀다. */
function maskAssignments(s) {
  let out = ''
  let copied = 0
  ASSIGNMENT.lastIndex = 0
  for (let m = ASSIGNMENT.exec(s); m; m = ASSIGNMENT.exec(s)) {
    const value = m.index + m[1].length
    if (s.startsWith('***', value)) {
      ASSIGNMENT.lastIndex = value + 3
      continue
    }
    out += s.slice(copied, value) + '***'
    copied = ASSIGNMENT.lastIndex
  }
  return out + s.slice(copied)
}

const trimSpaces = (s) => s.replace(/^ +/, '').replace(/(?<! ) +$/, '')

/** 남는 글이 없거나 글이 아니면 null. */
function clean(text, maxCodePoints) {
  if (typeof text !== 'string') return null
  let s = text
    .replace(CREDENTIALS, '***@')
    .replace(BARE_TOKENS, '***')
    .replace(URL_USER, '***@')
    .replace(DEVICE_TOKEN, '***')
  s = trimSpaces(maskAssignments(s).replace(SPACES, ' '))
  const points = Array.from(s)
  if (points.length > maxCodePoints) s = trimSpaces(points.slice(0, maxCodePoints).join(''))
  return s === '' ? null : s
}

module.exports = { clean }
