import React from 'react';
import { hex } from './api';
import { HubTitleCardPreview } from './HubTitleCardPreview';
import { Select } from './ui';
import presets from './titlePresentationPresets.json';
import './titlePresentation.css';

export const defaultPresentation = () => ({
  badge: 'leaf',
  rarity: 'none',
  theme: 'slate',
  edition: 'none',
  editionSubtitle: '',
  editionSeal: '',
  sourceLabel: '',
});

export function validatePresentation(value) {
  for (const [field, group] of [['badge', 'badges'], ['rarity', 'rarities'], ['theme', 'themes']]) {
    if (!presets[group].some(item => item.id === value?.[field])) throw new Error('请选择有效的卡片徽章、稀有度和主题预设。');
  }
  const edition = value?.edition || 'none';
  if (!presets.editions.some(item => item.id === edition)) throw new Error('请选择有效的典藏特装模板。');
  if ((value?.editionSubtitle || '').length > 32) throw new Error('典藏副标题最多 32 字。');
  if ((value?.editionSeal || '').length > 8) throw new Error('典藏印章最多 8 字。');
  const rawSourceLabel = value?.sourceLabel ?? '';
  if (typeof rawSourceLabel !== 'string') throw new Error('来源短语须为文字。');
  if (/[\u0000-\u001f\u007f-\u009f\u2028\u2029\ud800-\udfff§]/u.test(rawSourceLabel)) throw new Error('来源短语不可包含换行、控制字符或 §。');
  if (Array.from(rawSourceLabel.trim()).length > 16) throw new Error('来源短语最多 16 字。');
}

export const TitleCardPreview = HubTitleCardPreview;

export function PresentationFields({ title, onChange, disabled }) {
  const value = { ...defaultPresentation(), ...title.presentation };
  const editionPreset = presets.editions.find(item => item.id === value.edition) || presets.editions[0];
  const limited = value.edition && value.edition !== 'none';
  const select = (field, group, label) => (
    <div className="field-group">
      <span className="field-label">{label}</span>
      <Select
        label={label}
        value={value[field]}
        onChange={next => {
          if (field === 'edition') {
            const preset = presets.editions.find(item => item.id === next) || presets.editions[0];
            onChange({
              ...value,
              edition: next,
              rarity: next !== 'none' && value.rarity === 'none' ? 'edition' : value.rarity,
              editionSubtitle: next === 'none' ? '' : value.editionSubtitle || preset.subtitle,
              editionSeal: next === 'none' ? '' : value.editionSeal || preset.seal,
            });
            return;
          }
          onChange({ ...value, [field]: next });
        }}
        disabled={disabled}
        options={presets[group].map(item => ({
          value: item.id,
          label:
            field === 'theme' ? (
              <span className="title-theme-option">
                <span aria-hidden="true" className="title-theme-swatch" style={{ background: hex(item.accent) }} />
                {item.label}
              </span>
            ) : (
              item.label || '不标注'
            ),
        }))}
      />
    </div>
  );
  return (
    <section className="title-presentation-fields">
      <div className="section-heading">
        <span>玩家卡片样式</span>
        <span className="small-muted">实时预览</span>
      </div>
      <div className="form-columns">
        {select('badge', 'badges', '卡片徽章')}
        {select('rarity', 'rarities', '稀有度')}
      </div>
      <div className="form-columns">
        {select('theme', 'themes', '卡片主题')}
        {select('edition', 'editions', '典藏特装')}
      </div>
      <label>
        来源短语（选填，最多 16 字）
        <input
          value={value.sourceLabel ?? ''}
          aria-invalid={Array.from((value.sourceLabel ?? '').trim()).length > 16 || undefined}
          placeholder="例如：2027新春、2.7.1结档"
          disabled={disabled}
          onChange={e => onChange({ ...value, sourceLabel: e.target.value })}
        />
      </label>
      {limited && (
        <div className="form-columns">
          <label>
            典藏副标题
            <input
              value={value.editionSubtitle}
              maxLength={32}
              placeholder={editionPreset.subtitle}
              disabled={disabled}
              onChange={e => onChange({ ...value, editionSubtitle: e.target.value })}
            />
          </label>
          <label>
            火漆印章（建议 4 字）
            <input
              value={value.editionSeal}
              maxLength={8}
              placeholder={editionPreset.seal}
              disabled={disabled}
              onChange={e => onChange({ ...value, editionSeal: e.target.value })}
            />
          </label>
        </div>
      )}
      <TitleCardPreview title={title} />
      <p className="field-help">
        徽章、稀有度、来源短语与典藏特装用于 Hub 玩家卡片与详情页展示；来源短语留空则不显示，称号文字沿用原有颜色与渐变样式。
      </p>
    </section>
  );
}
