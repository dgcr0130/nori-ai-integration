import { createHash, randomUUID } from 'node:crypto'
import { expect, test, type Locator, type Page } from '@playwright/test'
import { candidateVersion, widgetDigest } from './consumer-fixtures'

const legacy = process.env.NORI_009_LEGACY_URL
const candidate = process.env.NORI_009_CANDIDATE_URL
const retention = process.env.NORI_009_RETENTION_URL
const username = process.env.NORI_009_TC_USER
const password = process.env.NORI_009_TC_PASSWORD
const normal = 'ETC_001 연결 상태 알려줘'
const partial = 'ETC_001 어제 마지막 통신부터 오늘 오전 9시까지 DLQ 보여 줘, 그리고 ETC_001 연결 상태도 알려줘'
const empty = 'ETC_002 모델 Flow 조회해 주세요'
const unobserved = 'ETC_002 연결 상태 알려줘'
const clarify = '설비 연결 상태 알려 주세요'
const legacyDigest = '58254fff8b7bcc20e778592dc7d11423baf754ce212395027664fc21c179ecf9'

test.use({ trace: 'off' })

interface Accepted { jobId: string; conversationId: string }
interface Result {
  jobId: string; jobStatus: string; resultAccess?: 'DENIED';
  result: { status: string; payload: { answer: { text: string; citations: { title: string; evidenceId: string }[] } } };
}

async function open(page: Page, url: string, version: string, digest: string, header = false): Promise<Locator> {
  await page.goto(url)
  if (header) {
    await page.getByLabel('예제 로그인 토큰').fill(process.env.EXAMPLE_LOGIN_TOKEN!)
  } else {
    await page.locator('#userId').fill(username!)
    await page.locator('#password').fill(password!)
    await page.locator('button[type="submit"]').click()
  }
  const session = page.waitForResponse(response => new URL(response.url()).pathname.endsWith('/api/ai/session') && response.ok())
  await page.getByRole('button', { name: 'AI 대화 열기', exact: true }).click()
  const response = await session
  expect((await response.json()).integrationVersion).toBe(version)
  const asset = await page.request.get(new URL('./assets/widget.js', response.url()).href)
  expect(asset.status()).toBe(200)
  expect(createHash('sha256').update(await asset.body()).digest('hex')).toBe(digest)
  const widget = page.locator('nori-ai-widget')
  await expect(widget.getByRole('textbox', { name: '질문', exact: true })).toBeEnabled()
  return widget
}

async function ask(page: Page, widget: Locator, query: string, reconnect = false) {
  if (reconnect) await page.route('**/events', async route => { await route.abort() }, { times: 1 })
  await widget.getByRole('textbox', { name: '질문', exact: true }).fill(query)
  const submitted = page.waitForResponse(response => response.request().method() === 'POST'
    && /\/api\/ai\/v1\/(query|conversations\/[^/]+\/messages)$/.test(new URL(response.url()).pathname))
  await widget.getByRole('button', { name: '보내기', exact: true }).click()
  const response = await submitted
  expect(response.status()).toBe(202)
  const accepted = await response.json() as Accepted
  const endpoint = new URL(response.url())
  endpoint.pathname = endpoint.pathname.replace(/\/v1\/.*$/, `/v1/analyses/${accepted.jobId}`)
  if (reconnect) {
    const button = widget.getByRole('button', { name: '다시 연결', exact: true })
    await expect(button).toBeVisible()
    await button.click()
  }
  let result: Result
  await expect.poll(async () => {
    const completed = await page.request.get(endpoint.href, { headers: response.request().headers() })
    expect(completed.status()).toBe(200)
    result = await completed.json() as Result
    return result.jobStatus
  }, { timeout: 45_000 }).toMatch(/^(?:SUCCEEDED|PARTIAL|FAILED)$/)
  const answer = widget.getByRole('region', { name: '답변', exact: true }).last()
  await expect(answer.locator('.answer-text')).toBeVisible()
  return { accepted, answer, endpoint, result: result!, headers: response.request().headers() }
}

async function reopen(page: Page, widget: Locator, conversation: string) {
  await widget.getByRole('button', { name: 'AI 대화 최소화', exact: true }).click()
  const restored = page.waitForResponse(response => response.request().method() === 'GET'
    && new URL(response.url()).pathname.endsWith(`/v1/conversations/${conversation}`))
  await page.getByRole('button', { name: 'AI 대화 열기', exact: true }).click()
  expect((await restored).status()).toBe(200)
}

async function rate(page: Page, answer: Locator, jobId: string) {
  const notice = `검토 확인 ${jobId.replace(/[^a-f]/g, '')}`
  await answer.getByText('의견 남기기', { exact: true }).click()
  await answer.getByRole('textbox', { name: '지적' }).fill(notice)
  const requests = () => page.waitForResponse(response => response.request().method() === 'PUT'
    && new URL(response.url()).pathname.endsWith(`/v1/answers/${jobId}/feedback`))
  const pending = requests()
  await answer.getByRole('button', { name: '도움이 안 됨', exact: true }).click()
  const response = await pending
  expect(response.status()).toBe(200)
  const receipt = await response.json() as { feedbackId: string; version: number; state: string }
  const repeated = requests()
  await answer.getByRole('button', { name: '도움이 안 됨', exact: true }).click()
  expect(await (await repeated).json()).toEqual(receipt)
  return { notice, receipt }
}

test('009 legacy 실제 TC 1.0.6에서 네 종류의 답변과 확인 메모를 보존한다', async ({ page }) => {
  test.skip(!legacy || !username || !password, '실제 TC 구판의 시험 주소와 계정이 필요합니다.')
  test.setTimeout(240_000)
  await page.clock.setFixedTime(new Date('2026-12-02T00:30:00+09:00'))
  const widget = await open(page, legacy!, '1.0.6', legacyDigest)
  for (const [query, status, contents] of [
    [normal, 'SUCCESS', /OFFLINE|연결 끊김/], [partial, 'PARTIAL', /보존/],
    [empty, 'EMPTY', /자료|근거/], [unobserved, 'PARTIAL', /관측|확인/], [clarify, 'FAILED', /알려|확인/],
  ] as const) {
    await widget.getByRole('button', { name: '새 대화', exact: true }).click()
    const accepted = await ask(page, widget, query, query === normal)
    expect(accepted.result.result.status).toBe(status)
    await expect(accepted.answer.locator('.answer-text')).toContainText(contents)
    const original = await accepted.answer.locator('.answer-text').innerText()
    await reopen(page, widget, accepted.accepted.conversationId)
    await expect(widget.locator('.answer-text').last()).toHaveText(original)
    if (query === normal || query === clarify) {
      const feedback = await rate(page, accepted.answer, accepted.accepted.jobId)
      if (query === clarify) {
        expect(accepted.result.result.payload.answer.citations).toEqual([])
        await widget.getByRole('button', { name: '검토', exact: true }).click()
        await widget.getByRole('button', { name: new RegExp(feedback.notice) }).click()
        await widget.getByRole('textbox', { name: '조치 메모' }).fill('추가 확인 안내를 검토했습니다.')
        const resolution = page.waitForResponse(response => response.request().method() === 'POST'
          && new URL(response.url()).pathname.endsWith(`/reviews/${feedback.receipt.feedbackId}/resolve`))
        await widget.getByRole('button', { name: '조치 제출' }).click()
        const saved = await resolution
        expect(saved.status()).toBe(200)
        expect(saved.request().postDataJSON()).toMatchObject({ cause: 'DOCUMENT', action: { locations: [] } })
        expect(await saved.json()).toEqual({ ...feedback.receipt, state: 'RESOLVED', version: feedback.receipt.version + 1 })
      }
    }
  }
})

test('009 candidate 실제 TC 후보에서 같은 Job의 출처를 펼치고 철회 뒤 본문을 지운다', async ({ page }) => {
  const revoke = process.env.NORI_009_TC_REVOKE_URL
  const fixture = process.env.NORI_009_TC_FIXTURE_TOKEN
  test.skip(!candidate || !username || !password || !revoke || !fixture, '권한 철회가 가능한 실제 TC 후보 시험이 필요합니다.')
  test.setTimeout(120_000)
  const widget = await open(page, candidate!, candidateVersion, await widgetDigest())
  const active = await ask(page, widget, normal)
  expect(active.result.result.status).toBe('SUCCESS')
  const citation = active.result.result.payload.answer.citations[0]!
  const source = page.waitForResponse(response => new URL(response.url()).pathname.endsWith(`/evidence/${citation.evidenceId}/source`))
  await active.answer.getByRole('button', { name: `[1] ${citation.title}`, exact: true }).click()
  const visible = await source
  expect(visible.status()).toBe(200)
  const data = await visible.json() as { maskedText: string }
  await expect(active.answer.getByText(data.maskedText, { exact: true })).toBeVisible()
  const other = await page.request.get(visible.url().replace(active.accepted.jobId, randomUUID()), { headers: visible.request().headers() })
  expect(other.status()).toBe(404)
  await active.answer.getByRole('button', { name: `[1] ${citation.title}`, exact: true }).click()
  expect((await page.request.post(revoke!, { headers: { 'X-Nori-Test-Token': fixture! } })).status()).toBe(204)
  await active.answer.getByRole('button', { name: `[1] ${citation.title}`, exact: true }).click()
  await expect(widget.getByText('결과를 읽을 권한이 없습니다.', { exact: true })).toBeVisible()
  await expect(widget.getByText(citation.title, { exact: false })).toHaveCount(0)
  await reopen(page, widget, active.accepted.conversationId)
  await expect(widget.getByText('결과를 읽을 권한이 없습니다.', { exact: true })).toBeVisible()
  const denied = await page.request.get(active.endpoint.href, { headers: active.headers })
  expect(Object.keys(await denied.json()).sort()).toEqual(['createdAt', 'jobId', 'jobStatus', 'resultAccess', 'terminalAt'])
})

test('009 retention 실제 Header 예제에서 보존 정본으로 두 의존 조회를 완료한다', async ({ page }) => {
  test.skip(!retention || !process.env.EXAMPLE_LOGIN_TOKEN, '보존 정본과 실제 Header 예제 시험 주소가 필요합니다.')
  test.setTimeout(120_000)
  const widget = await open(page, retention!, candidateVersion, await widgetDigest(), true)
  for (const [query, expected] of [
    ['LINE_1 2026-12-01T09:00:00Z부터 2026-12-01T09:40:00Z까지 마지막 통신 시각부터 10분간 다시 조회해 줘', /통신 이벤트 B|09:30/],
    ['LINE_1 2026-12-01T09:00:00Z부터 2026-12-01T09:40:00Z까지 마지막 통신 시각부터 2026-12-01T10:00:00Z까지 DLQ 보여 줘', /전달 실패 A|09:45/],
  ] as const) {
    await widget.getByRole('button', { name: '새 대화', exact: true }).click()
    const observed = await ask(page, widget, query)
    expect(observed.result.result.status).toBe('SUCCESS')
    await expect(observed.answer.locator('.answer-text')).toContainText(expected)
    const text = await observed.answer.locator('.answer-text').innerText()
    await reopen(page, widget, observed.accepted.conversationId)
    await expect(widget.locator('.answer-text').last()).toHaveText(text)
  }
})
