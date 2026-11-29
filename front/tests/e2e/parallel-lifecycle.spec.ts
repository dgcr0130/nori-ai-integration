import { test, expect, login, openWidget, send } from './backend'

// Node HTTP 대역으로 브라우저 수명을 확인합니다. 실제 TC/Java 풀의 검증은 starter 시험이 소유합니다.
test('재연결 중 같은 ID 효과는 한 번이며 늦은 작은 ID도 보존하고 terminal 뒤 결과를 조회한다', async ({ page, context, backend }) => {
  await login(context, backend)
  await openWidget(page, backend)
  const job = await send(page, backend)
  backend.event(job, 'job.started', '90071992547409930')
  await expect(page.getByRole('log')).toHaveText('답변을 준비하고 있습니다.')
  backend.event(job, 'tool.started', '90071992547409930')
  await expect(page.getByRole('log')).toHaveText('답변을 준비하고 있습니다.')
  backend.event(job, 'tool.started', '8')
  await expect(page.getByRole('log')).toHaveText('자료를 확인하고 있습니다.')
  backend.interrupt(job)
  await expect(page.getByText('연결이 끊겼습니다. 다시 연결하거나 결과를 조회해 주세요.')).toBeVisible()
  await page.getByRole('button', { name: '다시 연결', exact: true }).click()
  await expect.poll(() => backend.openStreams).toBe(1)
  expect(backend.apiRequests.filter(row => row.path.endsWith('/events')).at(-1)?.headers['last-event-id']).toBe('8')
  backend.event(job, 'job.completed', '7')
  await expect(page.getByRole('region', { name: '답변', exact: true })).toContainText('검증 답변')
  expect(backend.apiRequests.some(row => row.method === 'GET' && row.path.endsWith('/analyses/' + job))).toBe(true)
  await expect.poll(() => backend.openStreams).toBe(0)
})

test('coverage는 별도 진단이며 정상 답변과 종결 의미를 보존한다', async ({ page, context, backend }) => {
  await login(context, backend)
  await openWidget(page, backend)
  const job = await send(page, backend)
  const result = backend.result(job)
  const payload = { answer: { kind: 'ANSWER', text: '기존 정상 답변 원문', citations: [], sentences: [] }, coverage: [{ status: 'COLLECTED', requirement: { completion: 'UNVERIFIED' } }] }
  backend.failNext({ method: 'GET', path: new RegExp('/analyses/' + job + '$'), status: 200, body: { ...result, jobStatus: 'SUCCEEDED', result: { status: 'SUCCESS', errorCode: null, payload } } })
  backend.event(job, 'job.completed', '2')
  await expect(page.getByRole('region', { name: '답변', exact: true })).toContainText('기존 정상 답변 원문')
  await expect(page.getByRole('complementary', { name: '추가 근거 진단' })).toHaveText('요청과 답변의 근거 연결을 추가로 확인해야 합니다.')
  await expect(page.getByText('일부 자료를 확인할 수 없습니다.', { exact: true })).toHaveCount(0)
})

test('브라우저 이탈은 Job 취소와 구별하며 해제 시 HTTP 구독을 정리한다', async ({ page, context, backend }) => {
  await login(context, backend)
  await openWidget(page, backend)
  const job = await send(page, backend)
  await expect.poll(() => backend.openStreams).toBe(1)
  await page.locator('nori-ai-widget').evaluate(element => element.remove())
  await expect.poll(() => backend.openStreams).toBe(0)
  expect(backend.jobs.get(job)?.active).toBe(true)
  expect(backend.apiRequests.filter(row => row.path.endsWith('/cancel'))).toHaveLength(0)
})
