import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ArrowCounterClockwise, Eye, EyeSlash, FloppyDisk, MagnifyingGlass, Snowflake, Sparkle } from '@phosphor-icons/react';
import { api, failure, query } from './api.js';
import { Confirm } from '../titles/ui.jsx';
import './hub-newyear.css';

const DEFAULT_START_STR = '2026-12-31T00:00';
const DEFAULT_END_STR = '2027-01-05T00:00';
const SHANGHAI_OFFSET_MS = 8 * 3600 * 1000;

const PAPER_LABELS = {
  snow: '素雪棉笺',
  frost: '霜青冰笺',
  pine: '松烟暖纸',
  plum: '踏梅淡笺',
};

const MODE_LABELS = {
  off: '已关闭（off）',
  open: '活动开放中（open）',
  readonly: '只读留念（readonly）',
};

function msToShanghaiInput(ms) {
  if (!Number.isFinite(ms) || ms <= 0) return '';
  const shifted = new Date(ms + SHANGHAI_OFFSET_MS);
  const pad = n => String(n).padStart(2, '0');
  return `${shifted.getUTCFullYear()}-${pad(shifted.getUTCMonth() + 1)}-${pad(shifted.getUTCDate())}T${pad(shifted.getUTCHours())}:${pad(shifted.getUTCMinutes())}`;
}

function shanghaiInputToMs(value) {
  const match = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})$/.exec((value || '').trim());
  if (!match) return null;
  const [, y, m, d, hh, mm] = match.map(Number);
  return Date.UTC(y, m - 1, d, hh, mm, 0, 0) - SHANGHAI_OFFSET_MS;
}

function formatShanghaiTime(ms) {
  if (!Number.isFinite(ms) || ms <= 0) return '—';
  const shifted = new Date(ms + SHANGHAI_OFFSET_MS);
  const pad = n => String(n).padStart(2, '0');
  return `${shifted.getUTCFullYear()}.${pad(shifted.getUTCMonth() + 1)}.${pad(shifted.getUTCDate())} ${pad(shifted.getUTCHours())}:${pad(shifted.getUTCMinutes())}`;
}

export function HubNewYearWorkspace({ telemetry, toast, setUnsaved }) {
  const instance = telemetry?.platform?.instance || '';
  const revision = telemetry?.platform?.value?.newyearRevision || '';

  const [meta, setMeta] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');

  const [selectedArchive, setSelectedArchive] = useState('');
  const [mode, setMode] = useState('off');
  const [startInput, setStartInput] = useState(DEFAULT_START_STR);
  const [endInput, setEndInput] = useState(DEFAULT_END_STR);
  const [rewardTitleId, setRewardTitleId] = useState('');
  const [dirty, setDirty] = useState(false);
  const [switchTarget, setSwitchTarget] = useState(null);
  const [formRevision, setFormRevision] = useState('0');
  const configRequest = useRef(0);
  const wallRequest = useRef(0);
  const form = useRef({ dirty: false, archive: '' });
  form.current = { dirty, archive: selectedArchive };
  const [saving, setSaving] = useState(false);

  const [wishQuery, setWishQuery] = useState('');
  const [submittedQuery, setSubmittedQuery] = useState('');
  const [hiddenFilter, setHiddenFilter] = useState('all');
  const [wishPage, setWishPage] = useState(0);
  const [wishes, setWishes] = useState({ items: [], total: 0, page: 0, pageSize: 20, hasMore: false });
  const [wishesLoading, setWishesLoading] = useState(false);
  const [moderatingId, setModeratingId] = useState('');
  const [hideTargetId, setHideTargetId] = useState('');
  const [hideReason, setHideReason] = useState('');

  useEffect(() => {
    setUnsaved?.(dirty);
    const warn = event => { if (dirty) { event.preventDefault(); event.returnValue = ''; } };
    window.addEventListener('beforeunload', warn);
    return () => { setUnsaved?.(false); window.removeEventListener('beforeunload', warn); };
  }, [dirty, setUnsaved]);

  const hydrateForm = useCallback((data, archiveId) => {
    const targetArchive = archiveId || data?.activeArchiveId || data?.archives?.[0]?.id || '';
    const existing = (data?.configs || []).find(item => item.archiveId === targetArchive);
    setSelectedArchive(targetArchive);
    setFormRevision(existing?.revision || '0');
    if (existing) {
      setMode(existing.mode === 'open' ? 'auto' : existing.mode || 'off');
      setStartInput(msToShanghaiInput(existing.startAt) || DEFAULT_START_STR);
      setEndInput(msToShanghaiInput(existing.endAt) || DEFAULT_END_STR);
      setRewardTitleId(existing.rewardTitleId || '');
    } else {
      setMode('off');
      setStartInput(msToShanghaiInput(data?.defaultWindow?.startAt) || DEFAULT_START_STR);
      setEndInput(msToShanghaiInput(data?.defaultWindow?.endAt) || DEFAULT_END_STR);
      setRewardTitleId('');
    }
    setDirty(false);
  }, []);

  const loadConfigs = useCallback(async (reset = false) => {
    const id = ++configRequest.current;
    if (!form.current.archive) setLoading(true);
    try {
      const path = instance ? query('/newyear/configs', { instance }) : '/newyear/configs';
      const data = await api(path);
      if (id !== configRequest.current) return;
      setMeta(data);
      setError('');
      const current = form.current;
      if (!current.dirty || reset) {
        const keep = data.archives?.some(a => a.id === current.archive) ? current.archive : '';
        hydrateForm(data, keep);
      }
    } catch (err) {
      if (id === configRequest.current) setError(failure(err));
    } finally {
      if (id === configRequest.current) setLoading(false);
    }
  }, [instance, hydrateForm]);

  const loadWishes = useCallback(async (archiveId, page, qText, hFilter) => {
    const id = ++wallRequest.current;
    setWishesLoading(true);
    try {
      const params = { page, pageSize: 20 };
      if (instance) params.instance = instance;
      if (archiveId) params.archiveId = archiveId;
      if (qText) params.q = qText;
      if (hFilter === 'hidden') params.hidden = 'true';
      else if (hFilter === 'visible') params.hidden = 'false';
      const data = await api(query('/newyear/wishes', params));
      if (id !== wallRequest.current) return;
      setWishes(data);
      if (!data.items?.length && page > 0) setWishPage(Math.max(0, Math.ceil(data.total / 20) - 1));
    } catch (err) {
      if (id !== wallRequest.current) return;
      setWishes({ items: [], total: 0, hasMore: false });
      toast?.(failure(err));
    } finally {
      if (id === wallRequest.current) setWishesLoading(false);
    }
  }, [instance, toast]);

  useEffect(() => {
    if (!saving) loadConfigs();
    return () => { configRequest.current++; };
  }, [loadConfigs, revision, saving]);

  useEffect(() => {
    if (!meta || !selectedArchive) return;
    loadWishes(selectedArchive || meta.activeArchiveId || '', wishPage, submittedQuery, hiddenFilter);
    return () => { wallRequest.current++; };
  }, [meta, selectedArchive, wishPage, submittedQuery, hiddenFilter, loadWishes]);

  const activeConfig = useMemo(
    () => (meta?.configs || []).find(item => item.archiveId === selectedArchive) || null,
    [meta, selectedArchive]
  );

  const effectiveMode = activeConfig?.effectiveMode || 'off';

  const stale = dirty && (activeConfig?.revision || '0') !== formRevision;
  const onArchiveChange = nextArchive => {
    setSwitchTarget(null);
    setHideTargetId('');
    setHideReason('');
    hydrateForm(meta, nextArchive);
    setWishPage(0);
  };

  const handleSaveConfig = async event => {
    event.preventDefault();
    if (saving || stale || !selectedArchive) return;
    const startAt = shanghaiInputToMs(startInput);
    const endAt = shanghaiInputToMs(endInput);
    if (startAt === null || endAt === null) {
      toast?.('请填写有效的东八区开始与结束时间。');
      return;
    }
    if (endAt <= startAt) {
      toast?.('结束时间必须晚于开始时间。');
      return;
    }
    if (mode === 'auto' && !rewardTitleId.trim()) {
      toast?.('启用活动前，请先从称号目录中选择精确的活动限定称号 ID。');
      return;
    }
    setSaving(true);
    try {
      const path = instance ? query('/newyear/configs', { instance }) : '/newyear/configs';
      await api(path, {
        archiveId: selectedArchive, expectedRevision: formRevision,
        mode,
        startAt,
        endAt,
        rewardTitleId: rewardTitleId.trim(),
      });
      toast?.('2027 新岁活动配置已保存。');
      setDirty(false);
    } catch (err) {
      toast?.(failure(err));
    } finally {
      setSaving(false);
    }
  };

  const handleModerate = async (wishId, hidden, reason = '') => {
    setModeratingId(wishId);
    try {
      const path = instance ? query('/newyear/wishes/moderate', { instance }) : '/newyear/wishes/moderate';
      await api(path, { wishId, hidden, reason });
      setHideTargetId('');
      setHideReason('');
      toast?.(hidden ? '已隐藏该寄语（作者编辑不会自动恢复公开）。' : '已恢复该寄语公开展示。');
      await loadWishes(selectedArchive || meta?.activeArchiveId || '', wishPage, submittedQuery, hiddenFilter);
    } catch (err) {
      toast?.(failure(err));
    } finally {
      setModeratingId('');
    }
  };

  return (
    <div className="detail-scroll">
      <div className="detail-inner ny-admin-grid">
        {switchTarget !== null && <Confirm title="放弃未保存的修改？" label="放弃并读取" cancel={() => setSwitchTarget(null)} confirm={() => onArchiveChange(switchTarget)}>
        <p>当前草稿会被服务器已保存的内容替换。</p>
      </Confirm>}
      {stale && <div className="ny-error-banner" role="alert">活动配置已被其他管理员修改，草稿已保留。
        <button type="button" className="button secondary" onClick={() => setSwitchTarget(selectedArchive)}>读取最新配置</button>
      </div>}
      {error && <div className="ny-error-banner" role="alert">{error}</div>}

        <section className="ny-admin-card" aria-label="活动开关与限定称号配置">
          <div className="ny-admin-head">
            <div>
              <h2><Snowflake size={18} />2027 新岁活动配置（newyear-2027）</h2>
              <p>默认关闭。按实例与存档独立配置，开窗前保持关闭、过期自动降级只读留念，绝不按名称模糊发放称号。</p>
            </div>
            <div className="ny-admin-badges">
              <span className={`ny-badge is-${effectiveMode}`}>
                当前生效：{MODE_LABELS[effectiveMode] || effectiveMode}
              </span>
              {activeConfig && (
                <span className="ny-badge">
                  已盖章序列：{activeConfig.serialSeq ?? 0} 张
                </span>
              )}
            </div>
          </div>

          <form onSubmit={handleSaveConfig}>
            <div className="ny-form-grid">
              <div className="ny-field">
                <label htmlFor="ny-archive">目标存档</label>
                <select
                  id="ny-archive"
                  value={selectedArchive}
                  disabled={loading || saving}
                  onChange={e => dirty ? setSwitchTarget(e.target.value) : onArchiveChange(e.target.value)}
                >
                  {(meta?.archives || []).map(a => (
                    <option key={a.id} value={a.id}>
                      {a.name} {a.version || ''} {a.id === meta?.activeArchiveId ? '（当前周目）' : `（${a.status}）`}
                    </option>
                  ))}
                  {(!meta?.archives || meta.archives.length === 0) && (
                    <option value="">暂无可用存档</option>
                  )}
                </select>
                <span className="ny-field-hint">切换存档可查看或管理该存档的独立活动配置。</span>
              </div>

              <div className="ny-field">
                <label htmlFor="ny-mode">活动模式</label>
                <select
                  id="ny-mode"
                  value={mode}
                  disabled={loading || saving}
                  onChange={e => { setMode(e.target.value); setDirty(true); }}
                >
                  <option value="off">关闭（off · 常规手册）</option>
                  <option value="auto">按时间窗自动开放（auto · 开窗前关闭，过期只读）</option>
                  <option value="readonly">只读留念（readonly · 可看车票与墙，不可写）</option>
                </select>
                <span className="ny-field-hint">关闭后在线玩家会平稳降级，不会强制断线。</span>
              </div>

              <div className="ny-field">
                <label htmlFor="ny-title">限定称号精确 ID（必须来自当前目录）</label>
                <select
                  id="ny-title"
                  value={rewardTitleId}
                  disabled={loading || saving}
                  onChange={e => { setRewardTitleId(e.target.value); setDirty(true); }}
                >
                  <option value="">— 未配置限定称号 —</option>
                  {(meta?.titles || []).map(t => (
                    <option key={t.id} value={t.id} disabled={!t.issuable}>
                      {t.name} ({t.id} · {t.style || 'default'}{t.issuable ? '' : ' · 已停发'})
                    </option>
                  ))}
                </select>
                <span className="ny-field-hint">服务端仅按精确 ID 经 TitleService.grantWithReceipt 原子发放。</span>
              </div>

              <div className="ny-field">
                <label htmlFor="ny-start">开放开始时间（东八区 Asia/Shanghai）</label>
                <input
                  id="ny-start"
                  type="datetime-local"
                  value={startInput}
                  disabled={loading || saving}
                  onChange={e => { setStartInput(e.target.value); setDirty(true); }}
                />
                <span className="ny-field-hint">默认 2026-12-31 00:00（含）。</span>
              </div>

              <div className="ny-field">
                <label htmlFor="ny-end">开放结束时间（东八区 Asia/Shanghai）</label>
                <input
                  id="ny-end"
                  type="datetime-local"
                  value={endInput}
                  disabled={loading || saving}
                  onChange={e => { setEndInput(e.target.value); setDirty(true); }}
                />
                <span className="ny-field-hint">默认 2027-01-05 00:00（不含，到期自动只读留念）。</span>
              </div>
            </div>

            <div className="ny-form-actions">
              <div className="ny-action-group">
                <button
                  type="button"
                  className="button secondary"
                  disabled={loading || saving}
                  onClick={() => {
                    setStartInput(DEFAULT_START_STR);
                    setEndInput(DEFAULT_END_STR);
                    setDirty(true);
                  }}
                >
                  <ArrowCounterClockwise size={15} />恢复默认元旦窗口
                </button>
              </div>
              <div className="ny-action-group">
                {dirty && <span className="ny-field-hint">有未保存更改</span>}
                <button
                  type="submit"
                  className="button primary"
                  disabled={loading || saving || !selectedArchive || stale || !dirty}
                >
                  <FloppyDisk size={15} />{saving ? '保存中…' : '保存活动配置'}
                </button>
              </div>
            </div>
          </form>
        </section>

        <section className="ny-admin-card" aria-label="寄语墙内容审核">
          <div className="ny-admin-head">
            <div>
              <h2><Sparkle size={18} />2027 寄语审核与治理</h2>
              <p>隐藏后的不当寄语不再在公共寄语墙显示，且作者再次编辑不会自动解除隐藏；所有操作均写入管理员审计日志。</p>
            </div>
            <div className="ny-admin-badges">
              <span className="ny-badge">共 {wishes.total ?? 0} 条寄语</span>
            </div>
          </div>

          <form
            className="ny-filter-bar"
            onSubmit={e => {
              e.preventDefault();
              setWishPage(0);
              setSubmittedQuery(wishQuery.trim());
            }}
          >
            <input
              type="search" maxLength={64} aria-label="查找寄语"
              placeholder="按玩家名或寄语内容检索…"
              value={wishQuery}
              onChange={e => setWishQuery(e.target.value)}
            />
            <select
              aria-label="筛选隐藏状态"
              value={hiddenFilter}
              onChange={e => {
                setHiddenFilter(e.target.value);
                setWishPage(0);
              }}
            >
              <option value="all">全部寄语</option>
              <option value="visible">公开展示中</option>
              <option value="hidden">已隐藏</option>
            </select>
            <button type="submit" className="button secondary" disabled={wishesLoading}>
              <MagnifyingGlass size={15} />查询
            </button>
          </form>

          {wishesLoading ? (
            <p className="quiet-note">正在读取寄语列表…</p>
          ) : (wishes.items || []).length === 0 ? (
            <p className="quiet-note">当前筛选条件下暂无寄语记录。</p>
          ) : (
            <div className="ny-wish-list">
              {wishes.items.map(item => (
                <article
                  key={item.id}
                  className={`ny-wish-item ${item.hidden ? 'is-hidden' : ''}`}
                >
                  <div className="ny-wish-top">
                    <div className="ny-wish-meta">
                      <strong>{item.playerName}</strong>
                      <span className="ny-badge">{PAPER_LABELS[item.paper] || item.paper}</span>
                      <span>写于 {formatShanghaiTime(item.createdAt)}</span>
                      {item.updatedAt > item.createdAt && (
                        <span>修改于 {formatShanghaiTime(item.updatedAt)}</span>
                      )}
                      {item.hidden && <span className="ny-badge is-hidden">已隐藏</span>}
                    </div>
                    <div className="ny-action-group">
                      {item.hidden ? (
                        <button
                          type="button"
                          className="button secondary"
                          disabled={moderatingId === item.id}
                          onClick={() => handleModerate(item.id, false, '')}
                        >
                          <Eye size={14} />恢复展示
                        </button>
                      ) : (
                        <button
                          type="button"
                          className="button secondary"
                          disabled={moderatingId === item.id}
                          onClick={() => {
                            setHideTargetId(hideTargetId === item.id ? '' : item.id);
                            setHideReason('');
                          }}
                        >
                          <EyeSlash size={14} />隐藏寄语
                        </button>
                      )}
                    </div>
                  </div>
                  <p className="ny-wish-content">{item.content}</p>
                  {item.hidden && (
                    <div className="ny-wish-audit">
                      隐藏记录：{item.hiddenReason || '管理员手动隐藏'}
                      {item.hiddenAt > 0 ? ` · ${formatShanghaiTime(item.hiddenAt)}` : ''}
                    </div>
                  )}
                  {hideTargetId === item.id && !item.hidden && (
                    <div className="ny-wish-moderate">
                      <input
                        type="text"
                        maxLength={200}
                        placeholder="可选：填写隐藏原因（记入审计日志）"
                        value={hideReason}
                        onChange={e => setHideReason(e.target.value)}
                      />
                      <button
                        type="button"
                        className="button primary"
                        disabled={moderatingId === item.id}
                        onClick={() => handleModerate(item.id, true, hideReason)}
                      >
                        确认隐藏
                      </button>
                      <button
                        type="button"
                        className="button secondary"
                        onClick={() => setHideTargetId('')}
                      >
                        取消
                      </button>
                    </div>
                  )}
                </article>
              ))}
            </div>
          )}

          <div className="ny-pager">
            <span>第 {(wishes.page ?? 0) + 1} 页 · 共 {wishes.total ?? 0} 条</span>
            <div className="ny-action-group">
              <button
                type="button"
                className="button secondary"
                disabled={wishesLoading || wishPage <= 0}
                onClick={() => setWishPage(p => Math.max(0, p - 1))}
              >
                上一页
              </button>
              <button
                type="button"
                className="button secondary"
                disabled={wishesLoading || !wishes.hasMore}
                onClick={() => setWishPage(p => p + 1)}
              >
                下一页
              </button>
            </div>
          </div>
        </section>
      </div>
    </div>
  );
}
