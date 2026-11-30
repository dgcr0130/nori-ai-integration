import { test, expect } from '@playwright/test'
import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'

type User = { storageState: string; question: string; expectedAnswer: string; review: boolean }
type Inputs = { users: User[]; integrationVersion: string; widgetSha256: string }

// route 대역·가짜 cookie 없이 지정한 실제 로그인 상태와 실제 TC 페이지를 사용합니다.
test('실제 TC의 다섯 위젯은 서로 다른 대화와 결과를 유지한다', async ({ browser }, testInfo) => {
  test.setTimeout(240_000)
  const origin = process.env.AI_E2E_TC_ORIGIN
  const manifest = process.env.AI_E2E_AUTH_STATES_FILE
  if (!origin || !manifest) throw new Error('실제 TC origin과 사용자별 로그인 자료가 필요합니다.')
  const url = new URL(origin)
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) throw new Error('TC origin 형식이 잘못되었습니다.')
  const inputs = JSON.parse(readFileSync(manifest, 'utf8')) as Inputs
  expect(inputs.users).toHaveLength(5)
  expect(new Set(inputs.users.map(user => resolve(dirname(manifest), user.storageState))).size).toBe(5)
  expect(inputs.widgetSha256).toMatch(/^[a-f0-9]{64}$/)
  const contexts = await Promise.all(inputs.users.map(user => browser.newContext({ storageState: resolve(dirname(manifest), user.storageState) })))
  const calls: { user: number; jobId: string; conversationId: string; acceptedAt: number; completedAt: number }[] = []
  const subjects = new Set<string>()
  try {
    const pages = await Promise.all(contexts.map(context => context.newPage()))
    await Promise.all(pages.map(async (page, user) => {
      await page.goto(url.href)
      const session = await page.request.get(new URL('/api/ai/session', url).href)
      expect(session.ok()).toBe(true)
      const identity = await session.json() as { integrationVersion?: string; subject?: string; canReview?: boolean }
      expect(identity.integrationVersion).toBe(inputs.integrationVersion)
      expect(typeof identity.subject === 'string' && identity.subject.length > 0).toBe(true)
      expect(typeof identity.canReview).toBe('boolean')
      expect(identity.canReview).toBe(inputs.users[user]?.review)
      if (!identity.subject || subjects.has(identity.subject)) throw new Error('서로 다른 실제 사용자 다섯 명이 필요합니다.')
      subjects.add(identity.subject)
      const asset = await page.request.get(new URL('/api/ai/assets/widget.js', url).href)
      expect(asset.ok()).toBe(true)
      expect(createHash('sha256').update(await asset.body()).digest('hex')).toBe(inputs.widgetSha256)
      await page.getByRole('button', { name: 'AI 대화 열기', exact: true }).click()
      await expect(page.getByRole('button', { name: '새 대화', exact: true })).toBeEnabled()
      await page.getByRole('button', { name: '새 대화', exact: true }).click()
    }))
    expect(subjects.size).toBe(5)
    await Promise.all(pages.map(async (page, user) => {
      const input = inputs.users[user]
      if (!input || !input.question.trim() || !input.expectedAnswer.trim()) throw new Error('질문과 기대 사실이 필요합니다.')
      await page.getByRole('textbox', { name: '질문', exact: true }).fill(input.question)
      const accepted = page.waitForResponse(response => response.request().method() === 'POST' && /\/api\/ai\/v1\/query$/.test(new URL(response.url()).pathname))
      await page.getByRole('button', { name: '보내기', exact: true }).click()
      const response = await accepted
      expect(response.status()).toBe(202)
      const body = await response.json() as { jobId: string; conversationId: string }
      expect(body.jobId).not.toBe('')
      const row = { user, ...body, acceptedAt: Date.now(), completedAt: 0 }
      calls.push(row)
      await expect(page.getByRole('region', { name: '답변', exact: true })).toContainText(input.expectedAnswer, { timeout: 180_000 })
      const terminal = await page.request.get(new URL(`/api/ai/v1/analyses/${body.jobId}`, url).href)
      expect(terminal.status()).toBe(200)
      const result = await terminal.json() as { jobId?: string; jobStatus?: string; result?: { payload?: { answer?: { kind?: string; text?: string } } } }
      expect(result.jobId).toBe(body.jobId)
      expect(result.jobStatus).toMatch(/^(SUCCEEDED|PARTIAL)$/)
      expect(result.result?.payload?.answer?.kind).toBe('ANSWER')
      expect(result.result?.payload?.answer?.text).toContain(input.expectedAnswer)
      row.completedAt = Date.now()
    }))
    expect(new Set(calls.map(row => row.jobId)).size).toBe(5)
    expect(new Set(calls.map(row => row.conversationId)).size).toBe(5)
    expect(Math.max(...calls.map(row => row.acceptedAt))).toBeLessThan(Math.min(...calls.map(row => row.completedAt)))
    for (const row of calls) {
      const other = contexts[(row.user + 1) % contexts.length]
      if (!other) throw new Error('타 사용자 context가 없습니다.')
      const denied = await other.request.get(new URL(`/api/ai/v1/analyses/${row.jobId}`, url).href)
      expect(denied.status()).toBe(404)
    }
    // 모델/서버 revision과 검토 A→분류 B는 이 API로 관측되지 않으므로 별도 수용 근거가 필요합니다.
    await testInfo.attach('observed-widget-and-results', { body: JSON.stringify({ integrationVersion: inputs.integrationVersion, widgetSha256: inputs.widgetSha256, distinctSubjects: subjects.size, calls, runtimeRevisionBinding: 'UNVERIFIED', reviewProjectionHandoff: 'UNVERIFIED' }), contentType: 'application/json' })
  } finally {
    await Promise.all(contexts.map(context => context.close()))
  }
})
