import { defineConfig } from '@playwright/test'

export default defineConfig({
  testDir: './tests/e2e',
  fullyParallel: false,
  workers: 1,
  retries: 0,
  // 실제 TC 종단은 명시 origin·로그인 자료가 있을 때만 기본 대역 회귀와 함께 선택합니다.
  testIgnore: process.env.AI_E2E_TC_ORIGIN && process.env.AI_E2E_AUTH_STATES_FILE ? [] : ['**/parallel-end-to-end.spec.ts'],
  reporter: 'list',
  use: { browserName: 'chromium', headless: true },
})
