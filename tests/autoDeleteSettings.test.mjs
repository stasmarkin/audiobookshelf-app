import test from 'node:test'
import assert from 'node:assert/strict'
import { readFile } from 'node:fs/promises'

// Load the Nuxt ES module without changing this project's CommonJS package type.
const source = await readFile(new URL('../utils/autoDeleteSettings.js', import.meta.url), 'utf8')
const { normalizeDelayDays, normalizeLimitGb, downloadsFreeBytes, autoDeleteNeedsConfirmation, showsSkippedForLimit } = await import(`data:text/javascript;base64,${Buffer.from(source).toString('base64')}`)

test('a missing or unknown delay reads as one day, and zero stays right away', () => {
  assert.equal(normalizeDelayDays(null), 1)
  assert.equal(normalizeDelayDays(undefined), 1)
  assert.equal(normalizeDelayDays(5), 1)
  assert.equal(normalizeDelayDays(0), 0)
  assert.equal(normalizeDelayDays(7), 7)
})

test('a missing or unknown limit reads as off', () => {
  assert.equal(normalizeLimitGb(null), 0)
  assert.equal(normalizeLimitGb(3), 0)
  assert.equal(normalizeLimitGb(10), 10)
})

test('free space is that of the storage downloads go to', () => {
  const sd = { uuid: '79EC-9B33', mounted: true, freeBytes: 500 }
  assert.equal(downloadsFreeBytes({ downloadStorage: 'internal', internalFreeBytes: 100, sd }), 100)
  assert.equal(downloadsFreeBytes({ downloadStorage: 'sd:79EC-9B33', internalFreeBytes: 100, sd }), 500)
})

test('free space is unknown while the configured card is out or another one is in', () => {
  assert.equal(downloadsFreeBytes({ downloadStorage: 'sd:79EC-9B33', internalFreeBytes: 100, sd: null }), null)
  assert.equal(downloadsFreeBytes({ downloadStorage: 'sd:79EC-9B33', internalFreeBytes: 100, sd: { uuid: '79EC-9B33', mounted: false, freeBytes: 0 } }), null)
  assert.equal(downloadsFreeBytes({ downloadStorage: 'sd:79EC-9B33', internalFreeBytes: 100, sd: { uuid: 'OTHER', mounted: true, freeBytes: 7 } }), null)
  assert.equal(downloadsFreeBytes(null), null)
})

test('only Off to On asks for confirmation', () => {
  assert.equal(autoDeleteNeedsConfirmation(false, true), true)
  assert.equal(autoDeleteNeedsConfirmation(true, false), false)
  assert.equal(autoDeleteNeedsConfirmation(true, true), false)
  assert.equal(autoDeleteNeedsConfirmation(false, false), false)
  assert.equal(autoDeleteNeedsConfirmation(undefined, true), true)
})

test('the settings toggle never persists Off to On before the confirmation', async () => {
  const page = await readFile(new URL('../pages/settings.vue', import.meta.url), 'utf8')
  // not a v-model: the value only changes after the dialog is confirmed
  assert.ok(!/v-model="settings\.autoDeleteFinishedBooks"/.test(page))
  const fn = page.slice(page.indexOf('async requestAutoDelete'), page.indexOf('showDownloadsLimitOptions() {'))
  assert.ok(fn.indexOf('Dialog.confirm') < fn.indexOf('settings.autoDeleteFinishedBooks = true'))
  assert.ok(fn.indexOf('if (!value) return') < fn.indexOf('saveSettings()', fn.indexOf('Dialog.confirm')))
  assert.ok(fn.includes('confirmingAutoDelete'))
})

test('the skipped-for-the-limit line is hidden once the limit is above the one it was counted under', () => {
  const settings = (downloadsLimitGb, autoDownloadEnabled = true) => ({ downloadsLimitGb, autoDownloadEnabled })
  const storage = { skippedForLimit: 3, skippedAtLimitGb: 10 }
  assert.equal(showsSkippedForLimit(storage, settings(10)), true)
  assert.equal(showsSkippedForLimit(storage, settings(5)), true)
  assert.equal(showsSkippedForLimit(storage, settings(20)), false)
  assert.equal(showsSkippedForLimit(storage, settings(0)), false)
  assert.equal(showsSkippedForLimit(storage, settings(10, false)), false)
  assert.equal(showsSkippedForLimit({ skippedForLimit: 0, skippedAtLimitGb: null }, settings(10)), false)
  assert.equal(showsSkippedForLimit(null, settings(10)), false)
  // a count saved by the previous version has no limit recorded
  assert.equal(showsSkippedForLimit({ skippedForLimit: 3 }, settings(20)), true)
  assert.equal(showsSkippedForLimit({ skippedForLimit: 3, skippedAtLimitGb: null }, settings(20)), true)
})

test('the skipped-for-the-limit line says episodes do not fit, in the warning color', async () => {
  const strings = JSON.parse(await readFile(new URL('../strings/en-us.json', import.meta.url), 'utf8'))
  assert.ok(strings.LabelDownloadsSkippedForLimit.includes('{0}'))
  assert.match(strings.LabelDownloadsSkippedForLimit, /don't fit/)
  const page = await readFile(new URL('../pages/settings.vue', import.meta.url), 'utf8')
  const line = page.split('\n').find((l) => l.includes('LabelDownloadsSkippedForLimit'))
  assert.ok(line.includes('text-warning'))
  assert.ok(!line.includes('text-fg-muted'))
})
