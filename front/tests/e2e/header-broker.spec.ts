import { expect, test } from '@playwright/test'

const origin = process.env.NORI_HEADER_TEST_URL
const broker = process.env.NORI_BROKER_TEST_URL
const login = process.env.EXAMPLE_LOGIN_TOKEN

test.use({ trace: 'off' })

test('헤더 앱의 실제 위젯이 브로커 Job을 접수하고 SSE에서 취소를 받는다', async ({ page, request }) => {
  test.skip(!origin || !broker || !login, '실제 헤더 앱과 브로커 시험 주소가 필요합니다.')
  const host = new URL(origin!)
  const brokerHealth = await request.get(new URL('/health/ready', broker!).href)
  expect(brokerHealth.status()).toBe(200)
  expect((await request.get(new URL('/internal/ai/v1/access-decisions', host).href)).status()).toBe(404)

  await page.goto(host.href)
  await page.getByLabel('예제 로그인 토큰').fill(login!)
  await page.getByRole('button', { name: 'AI 대화 열기', exact: true }).click()
  const question = page.getByRole('textbox', { name: '질문', exact: true })
  await expect(question).toBeEnabled()
  await question.fill('통신 상태를 확인해 주세요.')

  const created = page.waitForResponse(response => new URL(response.url()).pathname === '/prefix/api/ai/v1/query'
    && response.request().method() === 'POST')
  const events = page.waitForResponse(response => new URL(response.url()).pathname.endsWith('/events')
    && response.request().method() === 'GET')
  await page.getByRole('button', { name: '보내기', exact: true }).click()
  const accepted = await created
  expect(accepted.status()).toBe(202)
  const reference: { jobId: string } = await accepted.json()
  const stream = await events
  expect(stream.status()).toBe(200)
  expect(new URL(stream.url()).pathname).toContain(reference.jobId)
  expect(stream.headers()['content-type']).toContain('text/event-stream')

  const cancelled = page.waitForResponse(response => new URL(response.url()).pathname.endsWith(`/${reference.jobId}/cancel`))
  await page.getByRole('button', { name: '취소', exact: true }).click()
  expect((await cancelled).status()).toBe(204)
  const visible = await request.get(new URL(`/prefix/api/ai/v1/analyses/${reference.jobId}`, host).href,
    { headers: { Authorization: `Bearer ${login}` } })
  expect(visible.status()).toBe(200)
  expect((await visible.json()).jobStatus).toBe('CANCELLED')
  const terminal = await request.get(stream.url(), { headers: { Authorization: `Bearer ${login}` } })
  expect(terminal.status()).toBe(200)
  expect((await terminal.text()).split(/\r?\n/).filter(line => line.startsWith('event:'))
    .map(line => line.slice('event:'.length).trim())).toContain('job.cancelled')
})
