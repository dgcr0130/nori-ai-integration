import { test, expect, type BrowserContext } from '@playwright/test'
import { createHash } from 'node:crypto'
import { readFileSync } from 'node:fs'
import { dirname, resolve } from 'node:path'
import { emptyReviewDraft, reviewAction, reviewDetail } from '../../src/review'

type User = { storageState: string; question: string; expectedAnswer: string; review: boolean }
type ReviewFixture = {
  reviewerUser: number; classifiedUser: number; feedbackId: string; version: number
  expectedQuestion: string; expectedComment: string
  action: { terms: Record<string, string>; locations: Record<string, unknown>[]
    correctAnswer: { sentences: { text: string; citations: number[] }[] }; expectedFacts: string[] }
}
type Inputs = { users: User[]; integrationVersion: string; widgetSha256: string; reviewFixture: ReviewFixture }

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
  const fixture = inputs.reviewFixture
  if (!fixture || ![fixture.reviewerUser, fixture.classifiedUser].every(index => Number.isInteger(index) && index >= 0 && index < 5)
    || fixture.reviewerUser === fixture.classifiedUser || !inputs.users[fixture.reviewerUser]?.review
    || !Number.isInteger(fixture.version) || fixture.version < 1 || !fixture.expectedQuestion?.trim()
    || typeof fixture.expectedComment !== 'string' || !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(fixture.feedbackId)) {
    throw new Error('전용 OPEN 문서 검토 자료와 서로 다른 검토자·후속 질문 사용자가 필요합니다.')
  }
  if (!fixture.action || !Object.keys(fixture.action.terms).some(term => term && inputs.users[fixture.classifiedUser]?.question.includes(term))) {
    throw new Error('후속 질문에는 지정한 문서 검토의 용어가 포함되어야 합니다.')
  }
  const contexts: BrowserContext[] = []
  const calls: { user: number; jobId: string; conversationId: string; acceptedAt: number; completedAt: number }[] = []
  const subjects = new Set<string>()
  const identities = new Map<number, string>()
  const authorization = new Map<number, Record<string, string>>()
  const streams = new Map<string, { user: number; status: number; contentType: string }[]>()
  try {
    for (const user of inputs.users) contexts.push(await browser.newContext({ storageState: resolve(dirname(manifest), user.storageState) }))
    const pages = await Promise.all(contexts.map(context => context.newPage()))
    pages.forEach((page, user) => page.on('response', response => {
      const responseUrl = new URL(response.url())
      const match = /^\/api\/ai\/v1\/analyses\/([^/]+)\/events$/.exec(responseUrl.pathname)
      if (responseUrl.origin !== url.origin || response.request().method() !== 'GET' || !match?.[1]) return
      const id = decodeURIComponent(match[1])
      const observed = streams.get(id) ?? []
      observed.push({ user, status: response.status(), contentType: response.headers()['content-type'] ?? '' })
      streams.set(id, observed)
    }))
    await Promise.all(pages.map(async (page, user) => {
      await page.goto(url.href)
      const sessionResponse = page.waitForResponse(response => response.request().method() === 'GET'
        && new URL(response.url()).origin === url.origin && new URL(response.url()).pathname === '/api/ai/session')
      await page.getByRole('button', { name: 'AI 대화 열기', exact: true }).click()
      const session = await sessionResponse
      expect(session.ok()).toBe(true)
      const identity = await session.json() as { integrationVersion?: string; subject?: string; canReview?: boolean }
      // 실제 위젯이 사용한 헤더만 같은 사용자 요청에 재사용합니다. 값은 로그·첨부에 남기지 않습니다.
      const headers = await session.request().allHeaders()
      authorization.set(user, headers.authorization ? { Authorization: headers.authorization } : {})
      expect(identity.integrationVersion).toBe(inputs.integrationVersion)
      expect(typeof identity.subject === 'string' && identity.subject.length > 0).toBe(true)
      expect(typeof identity.canReview).toBe('boolean')
      expect(identity.canReview).toBe(inputs.users[user]?.review)
      if (!identity.subject || subjects.has(identity.subject)) throw new Error('서로 다른 실제 사용자 다섯 명이 필요합니다.')
      subjects.add(identity.subject)
      identities.set(user, identity.subject)
      const asset = await page.request.get(new URL('/api/ai/assets/widget.js', url).href, { headers: authorization.get(user) })
      expect(asset.ok()).toBe(true)
      expect(createHash('sha256').update(await asset.body()).digest('hex')).toBe(inputs.widgetSha256)
      await expect(page.getByRole('button', { name: '새 대화', exact: true })).toBeEnabled()
      await page.getByRole('button', { name: '새 대화', exact: true }).click()
    }))
    expect(subjects.size).toBe(5)
    const reviewer = pages[fixture.reviewerUser]
    if (!reviewer) throw new Error('검토 사용자 페이지가 없습니다.')
    const currentSession = await reviewer.request.get(new URL('/api/ai/session', url).href, { headers: authorization.get(fixture.reviewerUser) })
    expect(currentSession.status()).toBe(200)
    const reviewerSession = await currentSession.json() as { subject?: string; canReview?: boolean; csrf?: { headerName?: string; token?: string } | null }
    expect(reviewerSession.canReview).toBe(true)
    if (reviewerSession.subject !== identities.get(fixture.reviewerUser)) throw new Error('검토 사용자 세션이 변경되었습니다.')
    const reviewUrl = new URL(`/api/ai/v1/reviews/${fixture.feedbackId}`, url).href
    const detailResponse = await reviewer.request.get(reviewUrl, { headers: authorization.get(fixture.reviewerUser) })
    expect(detailResponse.status()).toBe(200)
    const detail = reviewDetail(await detailResponse.json())
    expect(detail.feedback.feedbackId).toBe(fixture.feedbackId)
    expect(detail.feedback.state).toBe('OPEN')
    expect(detail.feedback.version).toBe(fixture.version)
    expect(detail.question === fixture.expectedQuestion && detail.feedback.comment === fixture.expectedComment).toBe(true)
    // 실시간 업무 근거만 있는 검토는 note 전용이므로 사전 갱신 시험에 사용하지 않습니다.
    expect(detail.evidence.some(evidence => evidence.sourceType === 'DOCUMENT')).toBe(true)
    const action = reviewAction({ ...emptyReviewDraft(), cause: 'RETRIEVAL', terms: JSON.stringify(fixture.action.terms),
      locations: JSON.stringify(fixture.action.locations), sentences: JSON.stringify(fixture.action.correctAnswer.sentences),
      expectedFacts: JSON.stringify(fixture.action.expectedFacts) }, detail)
    const reviewHeaders = { ...authorization.get(fixture.reviewerUser) }
    if (reviewerSession.csrf !== null && reviewerSession.csrf !== undefined) {
      const { headerName, token } = reviewerSession.csrf
      if (!headerName || !/^[A-Za-z0-9-]+$/.test(headerName) || !token) throw new Error('검토 요청 보호 자료 형식이 잘못되었습니다.')
      reviewHeaders[headerName] = token
    }
    const resolved = await reviewer.request.post(`${reviewUrl}/resolve`, { headers: reviewHeaders, data: { version: fixture.version, cause: 'RETRIEVAL', action } })
    expect(resolved.status()).toBe(200)
    const receipt = await resolved.json() as { feedbackId?: string; version?: number; state?: string }
    expect(receipt).toEqual({ feedbackId: fixture.feedbackId, version: fixture.version + 1, state: 'RESOLVED' })
    const savedReviewResponse = await reviewer.request.get(reviewUrl, { headers: authorization.get(fixture.reviewerUser) })
    expect(savedReviewResponse.status()).toBe(200)
    const savedReview = reviewDetail(await savedReviewResponse.json())
    expect(savedReview.feedback.state).toBe('RESOLVED')
    expect(savedReview.reviews.some(review => review.cause === 'RETRIEVAL')).toBe(true)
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
      const terminal = await page.request.get(new URL(`/api/ai/v1/analyses/${body.jobId}`, url).href, { headers: authorization.get(user) })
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
      const otherUser = (row.user + 1) % contexts.length
      const other = contexts[otherUser]
      if (!other) throw new Error('타 사용자 context가 없습니다.')
      // 타 사용자의 실제 인증으로 조회해야 인증 실패(401)가 아닌 소유권 거절(404)을 확인합니다.
      const denied = await other.request.get(new URL(`/api/ai/v1/analyses/${row.jobId}`, url).href, { headers: authorization.get(otherUser) })
      expect(denied.status()).toBe(404)
      expect(streams.get(row.jobId)?.some(stream => stream.user === row.user && stream.status === 200 && stream.contentType.startsWith('text/event-stream'))).toBe(true)
    }
    const classified = calls.find(row => row.user === fixture.classifiedUser)
    if (!classified) throw new Error('검토 뒤 새 질문 결과가 없습니다.')
    const followup = pages[fixture.classifiedUser]
    if (!followup) throw new Error('후속 질문 사용자 페이지가 없습니다.')
    const audit = await followup.request.get(new URL(`/api/ai/v1/audit/jobs/${classified.jobId}`, url).href, { headers: authorization.get(fixture.classifiedUser) })
    expect(audit.status()).toBe(200)
    const events = await audit.json() as { eventType?: string }[]
    expect(events.some(event => event.eventType === 'JOB_CLASSIFIED')).toBe(true)
    // 이 API에는 instance/config/model 지문·projection version이 없으므로 아래 연결까지 입증하지 않습니다.
    await testInfo.attach('observed-widget-and-results', { body: JSON.stringify({ integrationVersion: inputs.integrationVersion, widgetSha256: inputs.widgetSha256,
      distinctSubjects: subjects.size, calls, sseConnectionHeaders: calls.map(row => ({ jobId: row.jobId, responses: streams.get(row.jobId) })),
      reviewedFixture: { ...receipt, classifiedJobId: classified.jobId }, runtimeRevisionBinding: 'UNIMPLEMENTED_NO_PUBLIC_OBSERVATION',
      differentReplicaBinding: 'UNIMPLEMENTED_NO_PUBLIC_OBSERVATION', reviewProjectionVersionBinding: 'UNIMPLEMENTED_NO_PUBLIC_OBSERVATION', sseFrameReplay: 'UNVERIFIED' }), contentType: 'application/json' })
  } finally {
    await Promise.all(contexts.map(context => context.close()))
  }
})
