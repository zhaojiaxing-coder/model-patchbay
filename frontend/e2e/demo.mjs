import assert from 'node:assert/strict'
import { mkdir } from 'node:fs/promises'
import { chromium } from 'playwright'

// docs/16 §8. Run against the isolated local demo, never a paid provider.
assert.equal(process.env.PATCHBAY_FAKE_DEMO, '1', '需要先启动独立 FakeProvider 演示环境')
const dir = process.env.DEMO_OUTPUT ?? 'test-results'
await mkdir(dir, { recursive: true })
const browser = await chromium.launch({ channel: process.env.CHROME_CHANNEL ?? 'chrome' })
try {
  for (const [width, height] of [
    [1440, 900],
    [1280, 720],
  ]) {
    const context = await browser.newContext({
      viewport: { width, height },
      locale: 'zh-CN',
      recordVideo: { dir, size: { width, height } },
    })
    const page = await context.newPage()
    page.setDefaultTimeout(10000)
    const errors = []
    page.on('pageerror', (e) => errors.push(e.message))
    page.on('response', (r) => {
      if (r.status() >= 400) errors.push([r.status(), new URL(r.url()).pathname])
    })
    const button = (name) => page.getByRole('button', { name, exact: true })
    async function capture(view) {
      await page.screenshot({
        path: dir + '/' + width + '-' + view + '.png',
        fullPage: true,
        animations: 'disabled',
      })
      assert.equal(await page.evaluate(() => document.documentElement.scrollWidth), width, view + ' overflow')
      assert.deepEqual(errors, [])
      console.log(width, view)
      // Keep each view legible in the saved demo. Assertions use locators.
      await page.waitForTimeout(1300)
    }
    try {
      await page.goto('http://127.0.0.1:5173/')
      await button('退款多久到账？').click()
      assert.equal(await page.locator('textarea').inputValue(), '退款多久到账？')
      await button('发送').click()
      await button('查看本次调用').waitFor()
      await page.locator('textarea').fill('保留草稿')
      await capture('chat')
      await button('查看本次调用').click()
      await page.locator('.attempts strong').first().waitFor()
      await capture('trace')
      await button('客服').click()
      assert.equal(await page.locator('textarea').inputValue(), '保留草稿')
      if (process.env.DEMO_FAILURES === '1') {
        await page.locator('textarea').fill('退款多久到账？演示回退')
        await button('发送').click()
        await button('查看本次调用').click()
        await page.locator('.attempts strong').nth(1).waitFor()
        assert.equal(await page.locator('.attempts strong').count(), 2)
        assert.match(await page.locator('.attempts').innerText(), /RELEASED[\s\S]*SETTLED/)
        await capture('fallback')
        for (const scenario of ['断流', '停止']) {
          await page.reload()
          await page.locator('textarea').fill('退款多久到账？演示'+scenario)
          const state = page.waitForResponse(r=>r.url().includes('/turns/1'))
          await button('发送').click()
          if (scenario==='停止') {
            await page.locator('.bubble-assistant').filter({hasText:'[che'}).first().waitFor()
            await button('停止生成').click()
          }
          const response = await state
          let status=(await response.json()).data.status
          for (let i=0; i<12 && status==='PROCESSING'; i++) {
            await page.waitForTimeout(500)
            const next=page.waitForResponse(r=>r.url()===response.url())
            await button('同步结果').click()
            status=(await (await next).json()).data.status
          }
          assert.ok(['FAILED','COMPLETED'].includes(status), status)
          if(scenario==='断流') assert.equal(status,'FAILED')
          await capture(scenario==='断流'?'interrupted':'cancelled')
        }
      }
      await button('网关面板').click()
      await button('调用明细').focus()
      await page.keyboard.press('Tab')
      assert.ok(
        await button('评测任务').evaluate(
          (b) => b.matches(':focus-visible') && getComputedStyle(b).outlineStyle !== 'none',
        ),
      )
      await page.keyboard.press('Enter')
      if (width === 1440) {
        const created = page.waitForResponse(r => r.url().endsWith('/api/evaluations') && r.request().method() === 'POST')
        await button('新建评测').click()
        const { data } = await (await created).json()
        await page.locator('aside button[aria-pressed=true]').filter({hasText:data.runId.slice(0,8)}).waitFor()
      }
      await page.getByText('逐轮核对').waitFor({ timeout: 95000 })
      assert.ok((await page.locator('.job-grid article').innerText()).includes('模拟运行'))
      await capture('jobs')
      await button('检索对比').click()
      await button('对比检索').click()
      await page.locator('.channels details').first().click()
      assert.equal(await page.locator('.channels section').count(), 4)
      await capture('search')
      await button('策略报告').click()
      assert.equal(await page.locator('.strategy tbody tr').count(), 10)
      await capture('strategy')
    } catch (e) {
      console.error(errors, (await page.locator('body').innerText()).slice(0, 600))
      throw e
    } finally {
      const video = page.video()
      await context.close()
      await video.saveAs(dir + '/' + width + '.webm')
      await video.delete()
    }
  }
} finally {
  await browser.close()
}
