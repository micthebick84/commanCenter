// 직접 작업 카드의 동작 넷(설계 2026-12-26 §5.10) — 확인창 → POST → 상세 다시 읽기. 거절(409·503)은 서버의 글을 그대로 알린다.
// 동작의 응답은 쓰지 않는다 — 다른 동작처럼 상세를 다시 조회한다.
import { ref, type Ref } from 'vue'
import { useQuasar } from 'quasar'
import { failMsg } from '~/composables/failMessage'
import { confirmDialog } from '~/composables/confirmDialog'

export const WORK_TITLE_MAX = 200

/** 사람이 바로잡을 수 있는 단계 */
export type WorkStage = 'INTERVIEWING' | 'DESIGNING' | 'IMPLEMENTING'

export function useWorkRecordActions(task: Ref<{ id: number; title: string } | null>, reload: () => unknown) {
  const $q = useQuasar()
  const busy = ref(false)

  async function post(action: string, failName: string, body?: Record<string, unknown>) {
    if (busy.value || !task.value) return // 요청이 끝나기 전의 중복 클릭은 무시한다
    busy.value = true
    try {
      await useApi(`/api/tasks/${task.value.id}/work-record/${action}`, body ? { method: 'POST', body } : { method: 'POST' })
    } catch (e: unknown) {
      $q.notify({ type: 'negative', message: (e as { data?: { message?: string } })?.data?.message ?? failMsg(failName) })
    } finally {
      busy.value = false
      reload() // 거절됐어도 화면이 낡았을 수 있다
    }
  }

  function rename() {
    if (!task.value) return
    $q.dialog({
      title: '제목 바꾸기',
      prompt: {
        model: task.value.title,
        type: 'text',
        maxlength: WORK_TITLE_MAX,
        isValid: (v: string) => v.trim().length > 0 && [...v.trim()].length <= WORK_TITLE_MAX,
      },
      ok: { label: '바꾸기', flat: true, 'data-test': 'work-rename-ok' },
      cancel: { label: '취소', flat: true },
      persistent: true,
    }).onOk((title: string) => post('title', '제목 바꾸기', { title: title.trim() }))
  }

  function fixStage(status: WorkStage) {
    return post('stage', '단계 바로잡기', { status })
  }

  async function finish() {
    if (!(await confirmDialog($q, 'GitLab을 확인하지 않고 끝난 것으로 옮깁니다. 계속할까요?', { title: '끝났다고 표시', ok: '끝났다고 표시' }))) return
    await post('finish', '끝났다고 표시')
  }

  async function reopen() {
    if (!(await confirmDialog($q, '구현중으로 되돌립니다. 이미 올라간 커밋은 지난 일로 봅니다.', { title: '다시 열기', ok: '다시 열기' }))) return
    await post('reopen', '다시 열기')
  }

  return { busy, rename, fixStage, finish, reopen }
}
