'use strict'
// 시간·개수는 여기 한 곳에 둔다.
module.exports = Object.freeze({
  gitTimeoutMs: 3000,
  reflogEntries: 200, // 브랜치·HEAD 기록에서 읽는 줄
  visitedBranches: 10,
  countedCommits: 50,
  editedFiles: 200,
})
