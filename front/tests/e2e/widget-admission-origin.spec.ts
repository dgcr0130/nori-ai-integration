import type { Page } from '@playwright/test'
import { test, expect, login, openWidget, questionInput } from './backend'

const receipt = { idempotencyKey: '4a3142b1-76ea-4e87-9fc1-776732973f92', originProof: 'issued-origin-proof' }
const reloadNotice = '화면을 새로고침해 주세요. 접수 여부를 확인하지 못한 이전 질문은 다시 보내지 않습니다.'
const retry = (page: Page) => page.getByRole('button', { name: '다시 보내기', exact: true })

async function protectedSession(page: Page, getEpoch: () => string | undefined) {
  await page.route('**/api/ai/session', async route => {
    const response = await route.fetch()
    if (!response.ok()) { await route.fulfill({ response }); return }
    await route.fulfill({ response, json: { ...await response.json(), admissionOriginEpoch: getEpoch() } })
  })
}

async function ask(page: Page, query: string) {
  await questionInput(page).fill(query)
  await page.getByRole('button', { name: '보내기', exact: true }).click()
}

test('발급 응답 유실에 같은 nonce를, 접수 응답 유실에 같은 원래 질문과 증명을 재사용한다', async ({ page, context, backend }) => {
  const issuances: Array<{ body: string | null; epoch: string | undefined }> = []
  await login(context, backend)
  await protectedSession(page, () => '7')
  await page.route('**/api/ai/admission-origin', async route => {
    issuances.push({ body: route.request().postData(), epoch: route.request().headers()['x-nori-ai-admission-epoch'] })
    if (issuances.length === 1) { await route.abort('connectionreset'); return }
    await route.fulfill({ status: 200, json: receipt })
  })
  await openWidget(page, backend)
  await page.getByRole('button', { name: '새 대화', exact: true }).click()
  await expect.poll(() => backend.conversations.size).toBe(1)
  await expect(questionInput(page)).toBeEnabled()
  const conversationId = [...backend.conversations.keys()][0]
  const path = '/v1/conversations/' + conversationId + '/messages'
  const submissions = () => backend.apiRequests.filter(request => request.method === 'POST' && request.path.endsWith(path))
  backend.failNext({ method: 'POST', path: /\/messages$/, status: 504, afterAdmission: true, body: { code: 'GATEWAY_TIMEOUT' } })
  await ask(page, '설비 상태를 알려 주세요.')
  await expect(retry(page)).toBeEnabled()
  expect(submissions()).toHaveLength(0)
  await retry(page).click()
  await expect(retry(page)).toBeEnabled()
  expect(issuances).toHaveLength(2)
  expect(issuances[1]).toEqual(issuances[0])
  expect(issuances[0]?.epoch).toBe('7')
  const issued = JSON.parse(issuances[0]?.body ?? '') as { nonce: string; path: string; body: unknown }
  expect(issued.path).toBe(path)
  expect(issued.nonce).toMatch(/^[0-9a-f-]{36}$/)
  expect(backend.jobs.size).toBe(1)
  await retry(page).click()
  await expect(page.getByRole('button', { name: '취소', exact: true })).toBeEnabled()
  expect(issuances).toHaveLength(2)
  expect(submissions()).toHaveLength(2)
  for (const sent of submissions()) {
    expect(JSON.parse(sent.body)).toEqual(issued.body)
    expect(sent.body).toBe(submissions()[0]?.body)
    expect(sent.headers['idempotency-key']).toBe(receipt.idempotencyKey)
    expect(sent.headers['x-nori-ai-admission-origin']).toBe(receipt.originProof)
  }
  expect(backend.jobs.size).toBe(1)
})

test('갱신된 세션에서 응답이 유실된 이전 발급을 새 epoch로 보내지 않는다', async ({ page, context, backend }) => {
  let epoch = '7', issuances = 0
  await login(context, backend)
  await protectedSession(page, () => epoch)
  await page.route('**/api/ai/admission-origin', async route => {
    issuances++
    await route.abort('connectionreset')
  })
  await openWidget(page, backend)
  await ask(page, '이전 질문')
  await expect(retry(page)).toBeEnabled()
  epoch = '8'
  await retry(page).click()
  await expect(page.getByText(reloadNotice)).toBeVisible()
  await expect(retry(page)).toHaveCount(0)
  await expect(questionInput(page)).toHaveValue('')
  expect(issuances).toBe(1)
  expect(backend.jobs.size).toBe(0)
})

test('보호된 위젯은 확정 409 응답 뒤 발급이나 질문을 반복하지 않는다', async ({ page, context, backend }) => {
  let issuances = 0
  await login(context, backend)
  await protectedSession(page, () => '7')
  await page.route('**/api/ai/admission-origin', async route => {
    issuances++
    await route.fulfill({ status: 200, json: receipt })
  })
  backend.failNext({ method: 'POST', path: /\/query$/, status: 409, body: { error: 'ADMISSION_ORIGIN_REQUIRED', message: reloadNotice } })
  await openWidget(page, backend)
  await ask(page, '전환 이전 질문')
  await expect(page.getByText(reloadNotice)).toBeVisible()
  await expect(retry(page)).toHaveCount(0)
  await expect(questionInput(page)).toHaveValue('')
  expect(issuances).toBe(1)
  expect(backend.apiRequests.filter(request => request.path.endsWith('/query'))).toHaveLength(1)
  expect(backend.jobs.size).toBe(0)
})