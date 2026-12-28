'use strict'
// 시간·개수는 여기 한 곳에 둔다.
const HOUR = 60 * 60_000
const DAY = 24 * HOUR

module.exports = Object.freeze({
  gitTimeoutMs: 3000,
  reflogEntries: 200, // 브랜치·HEAD 기록에서 읽는 줄
  visitedBranches: 10,
  countedCommits: 50,
  editedFiles: 200,

  hookMs: 20_000, // 훅 하나의 전체 시간
  interruptMs: 1000, // Interrupt는 Claude Code가 기다린다
  lookMs: 14_000, // 이 뒤로는 폴더를 새로 보지 않는다(보낼 시간을 남긴다)
  lookEveryMs: 60_000, // 수정 훅이 한 폴더의 git을 다시 보는 간격
  revisitMs: 14 * DAY, // 세션을 열 때 다시 보는, 보낸 줄
  revisitLines: 10,
  neighbourMs: 12 * HOUR, // 옆 세션의 "작업 중"을 믿는 시간

  lockStaleMs: 10_000,
  lockWaitMs: 5000,
  linesPerItem: 20,
  keepMs: 30 * DAY, // 못 보낸 토막과 조용한 세션
  titleChars: 200,
  summaryChars: 300,

  sendTimeoutMs: 5000,
  itemsPerPost: 20,
  postBytes: 60 * 1024, // 서버 상한은 64KB
  pauseMs: DAY, // 서버가 모르는 레포
  retryMs: DAY, // 서버가 이만큼 처리하지 못한 토막은 버린다
})
