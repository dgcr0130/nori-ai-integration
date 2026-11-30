import { build } from 'esbuild'
import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { readFile, writeFile } from 'node:fs/promises'

// 실제 TSX 소비자를 메모리에서 렌더합니다. 서버·브라우저·임시 빌드 폴더가 필요하지 않습니다.
const compiled = await build({
  stdin: {
    contents: `import { createElement } from 'react';
      import { renderToStaticMarkup } from 'react-dom/server';
      import { AnswerView, displayAnswer, resultView } from './src/conversation';
      export { displayAnswer, resultView };
      export function render(result) {
        const model = { snapshot: () => ({ validating:false, blocked:false, ready:true, feedback:{} }) };
        return renderToStaticMarkup(createElement(AnswerView, {result, model}));
      }`,
    resolveDir: process.cwd(), loader: 'tsx',
  },
  bundle: true, platform: 'node', format: 'cjs', write: false,
})
const compiledModule = { exports: {} }
new Function('require', 'module', 'exports', compiled.outputFiles[0].text)(createRequire(import.meta.url), compiledModule, compiledModule.exports)
const { render, displayAnswer, resultView } = compiledModule.exports

test('서버 scenarioKind 확인 응답은 오류 문구 대신 좁은 질문으로 표시한다', () => {
  const result = resultView({jobId:'scenario', jobStatus:'FAILED', result:{payload:{},clarification:{reason:'PLAN_INVALID',fields:['scenarioKind']}}})
  const html = render(result)
  assert.ok(html.includes('모델 Message Flow, 실행한 데모, 배포 절차 중 어느 것인지'))
  assert.ok(!html.includes('답변 처리 중 오류가 발생했습니다.'))
  const denied = render({...result, denied:true})
  assert.ok(denied.includes('결과를 읽을 권한이 없습니다.'))
  assert.ok(!denied.includes('모델 Message Flow'))
  const unsupported = resultView({jobId:'write',jobStatus:'SUCCEEDED',result:{status:'UNSUPPORTED',payload:{status:'UNSUPPORTED'},clarification:null}})
  assert.ok(render(unsupported).includes('실행 지원 범위에 포함되지 않습니다.'))
  assert.ok(!render(unsupported).includes('완료'))
})

test('5단계 실제 응답의 본문과 부분 한계를 같은 소비자로 표시한다', { skip: !process.env.AIGW_STAGE5_WIDGET_RESULTS }, async () => {
  const rows = JSON.parse(await readFile(process.env.AIGW_STAGE5_WIDGET_RESULTS, 'utf8'))
  const rendered = []
  for (const row of rows) {
    if (!row.payload) continue
    const result = resultView({jobId:row.id,jobStatus:row.terminal.jobStatus,result:{status:row.terminal.resultStatus,payload:row.payload,clarification:null}})
    const html = render(result)
    if (row.payload.answer?.text) assert.ok(html.includes('답변'))
    if (row.payload.answer?.text.includes('확인하지 못한 요구와 범위')) assert.ok(html.includes('확인하지 못한 요구와 범위'))
    if (row.id === 'W01') assert.ok(html.includes('실행 지원 범위에 포함되지 않습니다.'))
    rendered.push({id:row.id,text:result.answer?.text ?? '',html})
  }
  if (process.env.AIGW_STAGE5_WIDGET_CAPTURE) await writeFile(process.env.AIGW_STAGE5_WIDGET_CAPTURE, JSON.stringify(rendered,null,2)+'\n',{encoding:'utf8',flag:'wx'})
})

test('원본값 [6] [1]과 요구 안내는 보존하고 정확한 생성 접미사만 제거한다', () => {
  const sentence = '원본 값은 [6] [1]입니다.'
  const notice = '\n\n확인하지 못한 요구와 범위:\n- 배포 결과 알려줘: 요구를 실행 계획에 연결하지 못했습니다'
  const answer = { text: sentence + '[8]' + notice, sentences:[{text:sentence,citations:[8]}], citations:[{number:8}] }
  assert.equal(displayAnswer(answer), sentence + notice)
  assert.ok(render({jobId:'j',jobStatus:'PARTIAL',denied:false,answer:{kind:'PARTIAL',text:displayAnswer(answer),citations:[]}}).includes('[6] [1]'))
  const ambiguous = { ...answer, text: sentence + '[8] ' + sentence + '[8]' + notice }
  assert.equal(displayAnswer(ambiguous), ambiguous.text)
})

test('확인된 값과 요구별 문서 부재·권한·누락범위가 같은 최종 본문에 표시된다', () => {
  const body = 'EQP_001 eqpPort: 6100[1]\n\n확인하지 못한 요구와 범위:\n- 모델 사용법: 답변에 필요한 문서 근거가 없습니다\n- EQP_002 등록정보: 조회 권한이 거부되었습니다\n- 어제 오류 모두: 보관 여부를 확인하지 못한 기간이 있습니다'
  const projected = displayAnswer({ text: body, sentences: [{text:'EQP_001 eqpPort: 6100', citations:[1]}], citations:[{number:1}] })
  const html = render({ jobId:'job', jobStatus:'PARTIAL', denied:false, answer:{kind:'PARTIAL',text:projected,citations:[]} })
  for (const text of ['EQP_001 eqpPort: 6100', '모델 사용법', '문서 근거가 없습니다', '조회 권한이 거부되었습니다', '보관 여부를 확인하지 못한 기간']) assert.ok(html.includes(text))
  assert.ok(!html.includes('일부 자료를 확인할 수 없습니다.'))
  assert.ok(!html.includes('일부 답변이 완료되었습니다.'))
  assert.ok(!projected.includes('6100[1]'))
})

test('정상 단일 답변과 NO_EVIDENCE 한계·거부 표시를 보존한다', () => {
  const ok = render({jobId:'j',jobStatus:'SUCCEEDED',denied:false,answer:{kind:'ANSWER',text:'EQP_001 eqpPort: 6100',citations:[]}})
  assert.ok(ok.includes('EQP_001 eqpPort: 6100')); assert.ok(!ok.includes('일부 자료'))
  const empty = render({jobId:'j',jobStatus:'PARTIAL',denied:false,answer:{kind:'NO_EVIDENCE',text:'근거 없음\n\n확인하지 못한 요구와 범위:\n- 모델 사용법: 답변에 필요한 문서 근거가 없습니다',citations:[]}})
  assert.ok(empty.includes('근거 없음')); assert.ok(empty.includes('문서 근거가 없습니다'))
  const denied = render({jobId:'j',jobStatus:'FAILED',denied:true,answer:{kind:'ANSWER',text:'보이면 안 되는 값',citations:[]}})
  assert.ok(denied.includes('결과를 읽을 권한이 없습니다.')); assert.ok(!denied.includes('보이면 안 되는 값'))
})

// 외부에서 고정한 실모델 결과만 opt-in으로 읽습니다. 원문이나 기대값을 이 소비자에서 고치지 않습니다.
test('실모델의 최종 문장·요구 한계와 원본 인용문자열을 실제 TSX에 전달한다', { skip: !process.env.AIGW_STAGE4_WIDGET_RESULTS }, async () => {
  const results = JSON.parse(await readFile(process.env.AIGW_STAGE4_WIDGET_RESULTS, 'utf8'))
  assert.equal(results.length, 13)
  const owners = process.env.AIGW_STAGE4_OWNER_RESULTS ? JSON.parse(await readFile(process.env.AIGW_STAGE4_OWNER_RESULTS, 'utf8')) : []
  if (owners.length) assert.deepEqual(owners.map(result => result.id).sort(), ['R01', 'R02', 'W01', 'W02'])
  const rendered = []
  for (const result of [...results, ...owners]) {
    const answer = result.payload.answer
    const text = displayAnswer(answer)
    const html = render({ jobId:result.id, jobStatus:result.terminal.jobStatus, denied:false, answer:{...answer,text} })
    for (const sentence of answer.sentences) assert.ok(html.includes(sentence.text.replaceAll('&','&amp;').replaceAll('<','&lt;').replaceAll('>','&gt;').replaceAll('"','&quot;').replaceAll("'",'&#x27;')), result.id)
    if (answer.text.includes('확인하지 못한 요구와 범위')) assert.ok(html.includes('확인하지 못한 요구와 범위'), result.id)
    if (result.id === 'D02') assert.ok(html.includes('[6] [1]'))
    if (result.id.startsWith('N')) assert.ok(html.includes('6100'), result.id)
    if (result.id.startsWith('R') || result.id.startsWith('W')) {
      const state = answer.sentences.find(sentence => sentence.text.includes('상태(status):'))
      assert.ok(state.text.includes('[등록 모델] 상태(status):'), result.id)
      assert.ok(html.includes(state.text), result.id)
      assert.ok(!text.includes('ETC_001 상태(status):'), result.id)
      assert.ok(!text.includes('26.07.11.0001'), result.id)
    }
    rendered.push({ id:result.id, text, html })
  }
  if (process.env.AIGW_STAGE4_WIDGET_CAPTURE) await writeFile(process.env.AIGW_STAGE4_WIDGET_CAPTURE, JSON.stringify(rendered, null, 2) + '\n', { encoding:'utf8', flag:'wx' })
})
