import { test, expect, login, openWidget, send } from './backend'
import { displayAnswer } from '../../src/conversation'
import { readFile, mkdir, writeFile } from 'node:fs/promises'
import { join } from 'node:path'

interface CapturedRow {
  id: string
  question: string
  terminal: { jobStatus: string; resultStatus: string; errorCode: string | null }
  payload: Record<string, unknown> & { answer?: Record<string, unknown>; clarification?: Record<string, unknown> }
}

const source = process.env.AIGW_STAGE8_WIDGET_RESULTS
const output = process.env.AIGW_STAGE8_WIDGET_OUT
const rows: CapturedRow[] = source ? JSON.parse(await readFile(source, 'utf8')) : []

// 현재 실모델 결과를 운영 위젯 번들에 재생한다. TC 운영 인증·업무 원천 E2E의 대체 근거로 쓰지 않는다.
for (const row of rows) test(`8단계 현재 응답 표시 ${row.id}`, async ({ page, context, backend }) => {
  if (!output) throw new Error('위젯 근거 출력 경로가 없습니다.')
  await mkdir(output, { recursive: true })
  const errors: string[] = []
  page.on('pageerror', error => errors.push(error.message))
  await login(context, backend)
  await openWidget(page, backend)
  const id = await send(page, backend, row.question)
  const envelope = {
    jobId: id, jobStatus: row.terminal.jobStatus, resultAccess: 'ALLOWED',
    result: { status: row.terminal.resultStatus, errorCode: row.terminal.errorCode,
      payload: row.payload, clarification: row.payload.clarification ?? null },
  }
  await page.route(`**/v1/analyses/${id}`, route => route.fulfill({ json: envelope }))
  const event = row.terminal.jobStatus === 'PARTIAL' ? 'job.partial'
    : row.terminal.jobStatus === 'FAILED' ? 'job.failed' : 'job.completed'
  backend.event(id, event, '2')
  const answer = page.getByRole('region', { name: '답변', exact: true })
  await expect(answer).toBeVisible()
  const body = row.payload.answer ? displayAnswer(row.payload.answer) : null
  if (body !== null) await expect(answer.locator('.answer-text')).toHaveText(body)
  if (row.payload.clarification?.fields instanceof Array && row.payload.clarification.fields.includes('scenarioKind')) {
    await expect(answer).toContainText('모델 Message Flow, 실행한 데모, 배포 절차 중 어느 것인지')
  }
  const text = await answer.innerText()
  const layout = await page.locator('nori-ai-widget').evaluate(element => {
    const root = element.shadowRoot
    const main = root?.querySelector('.conversation-main') ?? root?.querySelector('main')
    return { shadowRoot: !!root, viewportWidth: innerWidth,
      width: main?.getBoundingClientRect().width ?? null,
      scrollWidth: main?.scrollWidth ?? null, clientWidth: main?.clientWidth ?? null }
  })
  expect(layout.shadowRoot).toBe(true)
  expect(errors).toEqual([])
  expect(backend.errors).toEqual([])
  await writeFile(join(output, `${row.id}.json`), JSON.stringify({ id: row.id, mode: 'CURRENT_MODEL_PAYLOAD_REPLAY_REAL_WIDGET_LOCAL_BACKEND_DOUBLE', text, expectedBody: body, errors, layout,
    apiPaths: backend.apiRequests.map(request => ({ method: request.method, path: request.path })) }, null, 2) + '\n')
  if (['Q01', 'Q02', 'Q03', 'Q04', 'Q05', 'Q06', 'Q07', 'Q08', 'Q02V', 'Q08V', 'M01', 'R07', 'R08'].includes(row.id)) {
    await page.screenshot({ path: join(output, `${row.id}.png`), fullPage: true })
  }
})

if (rows.some(row => row.id === 'Q03')) test('8단계 결과 접근 거부는 모델 본문을 표시하지 않는다', async ({ page, context, backend }) => {
  const row = rows.find(value => value.id === 'Q03')
  if (!row || !output) throw new Error('등록 응답 근거가 없습니다.')
  await login(context, backend)
  await openWidget(page, backend)
  const id = await send(page, backend, row.question)
  // 결과 조회 시점의 DENIED 계약이며 실제 사용자 권한을 만드는 fixture가 아니다.
  await page.route(`**/v1/analyses/${id}`, route => route.fulfill({ json: { jobId: id, jobStatus: 'SUCCEEDED', resultAccess: 'DENIED' } }))
  backend.event(id, 'job.completed', '2')
  await expect(page.getByText('결과를 읽을 권한이 없습니다.', { exact: true })).toBeVisible()
  if (!row.payload.answer) throw new Error('등록 답변 본문이 없습니다.')
  await expect(page.getByText(displayAnswer(row.payload.answer), { exact: true })).toHaveCount(0)
  await page.screenshot({ path: join(output, 'access-denied.png'), fullPage: true })
})
