import test from 'node:test';
import assert from 'node:assert/strict';
import {
  SEASON_PAPER_OPTIONS,
  normalizeSeasonPaper,
  normalizeFortuneSettings,
  formatSeasonPaper,
  displayFieldValue,
  resolvePaperTier,
} from '../src/fortune/model.js';

test('seasonPaper options match the unified contract', () => {
  assert.deepEqual(SEASON_PAPER_OPTIONS, [
    { value: 'none', label: '常规宣纸（默认）' },
    { value: 'winter_frost', label: '冬日霜雪 · 素雪笺 / 霜雪银笺' },
  ]);
});

test('missing or unknown seasonPaper safely falls back to none without mutating input', () => {
  assert.equal(normalizeSeasonPaper('winter_frost'), 'winter_frost');
  assert.equal(normalizeSeasonPaper('none'), 'none');
  assert.equal(normalizeSeasonPaper(undefined), 'none');
  assert.equal(normalizeSeasonPaper(null), 'none');
  assert.equal(normalizeSeasonPaper(''), 'none');
  assert.equal(normalizeSeasonPaper('spring_petal'), 'none');

  const legacySettings = { enabled: true, timezone: 'Asia/Shanghai', revision: 2 };
  const normalized = normalizeFortuneSettings(legacySettings);
  assert.equal(normalized.seasonPaper, 'none');
  assert.equal(normalized.timezone, 'Asia/Shanghai');
  assert.equal('seasonPaper' in legacySettings, false);

  const winterSettings = normalizeFortuneSettings({ enabled: true, seasonPaper: 'winter_frost' });
  assert.equal(winterSettings.seasonPaper, 'winter_frost');
});

test('audit display renders Chinese seasonPaper values while preserving other field semantics', () => {
  assert.equal(formatSeasonPaper('none'), '常规宣纸');
  assert.equal(formatSeasonPaper('winter_frost'), '冬日霜雪');
  assert.equal(formatSeasonPaper(null), '常规宣纸');
  assert.equal(formatSeasonPaper(undefined), '常规宣纸');
  assert.equal(formatSeasonPaper(''), '常规宣纸');
  assert.equal(formatSeasonPaper('future_season'), 'future_season');

  assert.equal(displayFieldValue('none', 'seasonPaper'), '常规宣纸');
  assert.equal(displayFieldValue('winter_frost', 'seasonPaper'), '冬日霜雪');
  assert.equal(displayFieldValue(null, 'seasonPaper'), '常规宣纸');
  assert.equal(displayFieldValue(true, 'enabled'), '开启');
  assert.equal(displayFieldValue(false, 'recovery'), '关闭');
  assert.equal(displayFieldValue(['一', '二'], 'poem'), '一\n二');
  assert.equal(displayFieldValue(null, 'title'), '—');
});

test('resolvePaperTier splits winter_frost into silver for top grades and snow for standard grades', () => {
  for (const grade of ['上上签', '上吉签']) {
    assert.deepEqual(resolvePaperTier('winter_frost', grade), {
      style: 'winter_frost',
      tier: 'silver',
      label: '霜雪银笺',
      badge: '冬驿 · 霜雪银笺',
    });
  }
  for (const grade of ['中平签', '小凶签', '下下签', '']) {
    assert.deepEqual(resolvePaperTier('winter_frost', grade), {
      style: 'winter_frost',
      tier: 'snow',
      label: '素雪笺',
      badge: '冬驿 · 素雪笺',
    });
  }
  for (const style of [undefined, null, '', 'none', 'unknown']) {
    assert.equal(resolvePaperTier(style, '上上签'), null);
    assert.equal(resolvePaperTier(style, '中平签'), null);
  }
});
