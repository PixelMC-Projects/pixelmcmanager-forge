import React, { useEffect, useMemo, useState } from 'react';
import {
  Check,
  ClockCounterClockwise,
  Copy,
  DownloadSimple,
  ListDashes,
  MagnifyingGlass,
  Plus,
  Rows,
  ShieldCheck,
  UserPlus,
  Users,
} from '@phosphor-icons/react';
import { PlayerAvatar } from '../PlayerAvatar';
import { MessageEditor } from '../MessageEditor';
import { MessagePreview } from '../MessagePreview';
import { SortLabel } from '../titles/SortLabel';
import { Confirm, Empty, ErrorNotice, Modal, Pagination, Switch, useDebounced } from '../titles/ui';
import '../titles/module.css';
import './whitelist.css';

export const DEFAULT_WHITELIST_TEMPLATE = [
  '&6&lPixelMC 白名单',
  '&7你好，&b{player}&7，你尚未加入服务器白名单',
  '&f为了快速且安全地核验身份，请将核验码交给服主',
  '&8[&e&l{code}&8]',
  '&c如果你并不在QQ群 &f[&b{group}&f] &c内，你的白名单将不予加入',
].join('\n');

const ACTION_LABELS = {
  APPROVE_CODE: '核验码通过',
  ADD_MANUAL: '手动添加',
  IMPORT_HISTORY: '历史玩家导入',
  UPDATE_NOTE: '修改备注',
  REMOVE: '移除白名单',
  REMOVE_KICK: '移除并踢出',
  DISMISS_BLOCK: '忽略拦截记录',
  TOGGLE_ENABLED: '切换白名单开关',
  UPDATE_SETTINGS: '修改拒登设置',
};

function formatDateTime(ts) {
  if (!ts) return '—';
  const d = new Date(ts);
  if (Number.isNaN(d.getTime())) return '—';
  const pad = n => String(n).padStart(2, '0');
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`;
}

function normalizeCode(raw) {
  return String(raw || '')
    .toUpperCase()
    .replace(/[^A-Z0-9]/g, '');
}

function remainMinutes(expiresAt, now) {
  if (!expiresAt) return 0;
  return Math.max(0, Math.ceil((expiresAt - now) / 60000));
}

function sourceText(row) {
  if (row.source === 'code') return row.sourceDetail ? `核验码 · ${row.sourceDetail}` : '核验码通过';
  if (row.source === 'history') return '历史导入';
  return '手动添加';
}

function ManualAddModal({ close, onSubmit }) {
  const [query, setQuery] = useState('');
  const [note, setNote] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const submit = async event => {
    event.preventDefault();
    const cleaned = query.trim();
    if (!cleaned) {
      setError('请输入正版游戏名或玩家 UUID。');
      return;
    }
    setBusy(true);
    setError('');
    try {
      await onSubmit({ identifier: cleaned, note: note.trim() });
      close();
    } catch (err) {
      setError(err?.message || String(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      title="手动添加白名单"
      subtitle="白名单 · 提前开通"
      close={close}
      drawer={false}
      busy={busy}
      footer={
        <>
          <button className="button secondary" disabled={busy} onClick={close}>
            取消
          </button>
          <button className="button primary" type="submit" form="wl-manual-add-form" disabled={busy || !query.trim()}>
            {busy ? '正在查询并写入…' : '加入白名单'}
          </button>
        </>
      }
    >
      <div className="editor-body">
        <ErrorNotice error={error} />
        <form id="wl-manual-add-form" className="form-group" onSubmit={submit}>
          <label>
            游戏名或正版 UUID
            <input
              autoFocus
              autoComplete="off"
              spellCheck={false}
              placeholder="例如 Steve 或 069a79f4-44e9-4726-a5be-fca90e38aaf5"
              value={query}
              onChange={e => setQuery(e.target.value)}
              disabled={busy}
            />
          </label>
          <label>
            备注（选填）
            <input
              maxLength={120}
              placeholder="例如 抖音好友 / QQ 123456"
              value={note}
              onChange={e => setNote(e.target.value)}
              disabled={busy}
            />
          </label>
          <p className="field-help">
            正版服将自动解析并按 UUID 绑定，玩家后续改名不会失效；提交后实时同步至游戏服，无需重启。
          </p>
        </form>
      </div>
    </Modal>
  );
}

function HistoryImportModal({ candidates, close, onSubmit }) {
  const [search, setSearch] = useState('');
  const [selected, setSelected] = useState(() => new Set());
  const [batchNote, setBatchNote] = useState('老玩家导入');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const filtered = useMemo(() => {
    const q = search.trim().toLowerCase();
    if (!q) return candidates;
    return candidates.filter(
      p => p.name.toLowerCase().includes(q) || p.id.toLowerCase().includes(q),
    );
  }, [candidates, search]);

  const toggle = id => {
    setSelected(prev => {
      const next = new Set(prev);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  const toggleAllVisible = () => {
    setSelected(prev => {
      const next = new Set(prev);
      const all = filtered.length > 0 && filtered.every(p => next.has(p.id));
      filtered.forEach(p => {
        if (all) next.delete(p.id);
        else next.add(p.id);
      });
      return next;
    });
  };

  const submit = async () => {
    if (!selected.size) return;
    setBusy(true);
    setError('');
    try {
      await onSubmit({ playerIds: [...selected], note: batchNote.trim() });
      close();
    } catch (err) {
      setError(err?.message || String(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      title="从历史玩家导入"
      subtitle={`未在白名单中的历史玩家 · 共 ${candidates.length} 人`}
      close={close}
      wide
      busy={busy}
      footer={
        <>
          <span>已勾选 {selected.size} 人</span>
          <button className="button secondary" disabled={busy} onClick={close}>
            取消
          </button>
          <button className="button primary" disabled={busy || !selected.size} onClick={submit}>
            {busy ? '正在导入…' : `导入所选 (${selected.size})`}
          </button>
        </>
      }
    >
      <div className="editor-body">
        <ErrorNotice error={error} />
        <div className="form-group">
          <div className="input-action">
            <input
              placeholder="搜索历史玩家名或 UUID…"
              value={search}
              onChange={e => setSearch(e.target.value)}
              disabled={busy}
            />
            <button type="button" className="button secondary" onClick={toggleAllVisible} disabled={!filtered.length}>
              {filtered.length > 0 && filtered.every(p => selected.has(p.id)) ? '取消全选' : '全选当前'}
            </button>
          </div>
          <label>
            批量备注（选填）
            <input
              maxLength={120}
              placeholder="例如 2.7.1 老玩家"
              value={batchNote}
              onChange={e => setBatchNote(e.target.value)}
              disabled={busy}
            />
          </label>
        </div>

        {filtered.length ? (
          <div className="wl-import-list" role="group" aria-label="可导入的历史玩家">
            {filtered.map(player => (
              <label key={player.id} className="wl-import-row">
                <input
                  type="checkbox"
                  checked={selected.has(player.id)}
                  onChange={() => toggle(player.id)}
                  disabled={busy}
                />
                <div className="wl-player-cell">
                  <PlayerAvatar player={{ id: player.id, name: player.name }} />
                  <span className="wl-player-id">
                    <span className="wl-player-name">
                      <span className={`status-dot ${player.online ? 'online' : ''}`} />
                      {player.name}
                    </span>
                    <small className="mono wl-player-uuid" title={player.id}>
                      {player.id}
                    </small>
                  </span>
                </div>
                <div className="wl-import-meta">
                  <span>累计 {player.playtimeLabel}</span>
                  <time>上次 {formatDateTime(player.lastSeen)}</time>
                </div>
              </label>
            ))}
          </div>
        ) : (
          <Empty icon={Users} title={candidates.length ? '没有匹配的历史玩家' : '所有历史玩家均已在白名单中'}>
            {candidates.length ? '请调整搜索关键词。' : '不需要再进行历史导入。'}
          </Empty>
        )}
      </div>
    </Modal>
  );
}

function EditNoteModal({ member, close, onSubmit }) {
  const [note, setNote] = useState(member.note || '');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');

  const submit = async event => {
    event.preventDefault();
    setBusy(true);
    setError('');
    try {
      await onSubmit(member.id, note.trim());
      close();
    } catch (err) {
      setError(err?.message || String(err));
    } finally {
      setBusy(false);
    }
  };

  return (
    <Modal
      title={`编辑备注 · ${member.name}`}
      subtitle={member.id}
      close={close}
      drawer={false}
      busy={busy}
      footer={
        <>
          <button className="button secondary" disabled={busy} onClick={close}>
            取消
          </button>
          <button className="button primary" type="submit" form="wl-note-form" disabled={busy}>
            {busy ? '保存中…' : '保存备注'}
          </button>
        </>
      }
    >
      <div className="editor-body">
        <ErrorNotice error={error} />
        <form id="wl-note-form" className="form-group" onSubmit={submit}>
          <label>
            玩家备注
            <input
              autoFocus
              maxLength={120}
              placeholder="例如 抖音来的小李 / QQ 123456"
              value={note}
              onChange={e => setNote(e.target.value)}
              disabled={busy}
            />
          </label>
          <p className="field-help">备注仅管理员可见，用于记录来源、QQ 或邀请人，跨整合包保留。</p>
        </form>
      </div>
    </Modal>
  );
}

function DisconnectScreenPreview({ template, qqGroup, codeEnabled, codeTtlMinutes }) {
  const [copiedKey, setCopiedKey] = useState('');
  const sampleCode = 'K7M-429';
  const values = {
    player: 'Steve',
    code: codeEnabled ? sampleCode : '未启用',
    group: qqGroup || '123456789',
    ttl: String(codeTtlMinutes || 15),
    uuid: '069a79f4-44e9-4726-a5be-fca90e38aaf5',
  };

  const copyDemo = (key, text) => {
    navigator.clipboard?.writeText(text).catch(() => {});
    setCopiedKey(key);
    setTimeout(() => setCopiedKey(cur => (cur === key ? '' : cur)), 1600);
  };

  return (
    <div className="preview-section">
      <div className="section-heading">
        <span>游戏内拒登界面实时预览</span>
        <span className="small-muted">深浅主题均保持游戏真实深色底</span>
      </div>
      <div className="wl-mc-screen">
        <div className="wl-mc-screen-label">
          <span>连接已断开</span>
          <span className="mono">DisconnectedScreen</span>
        </div>
        <div className="wl-mc-message">
          <MessagePreview text={template || DEFAULT_WHITELIST_TEMPLATE} values={values} />
        </div>
        <div className="wl-mc-buttons">
          <div className="wl-mc-hub-row">
            {codeEnabled && (
              <button
                type="button"
                className={`wl-mc-btn ${copiedKey === 'code' ? 'copied' : ''}`}
                onClick={() => copyDemo('code', sampleCode)}
              >
                {copiedKey === 'code' ? <Check size={13} /> : <Copy size={13} />}
                <span>{copiedKey === 'code' ? '已复制核验码' : '复制核验码'}</span>
              </button>
            )}
            <button
              type="button"
              className={`wl-mc-btn ${copiedKey === 'group' ? 'copied' : ''}`}
              style={!codeEnabled ? { gridColumn: '1 / -1' } : undefined}
              onClick={() => copyDemo('group', qqGroup || '123456789')}
            >
              {copiedKey === 'group' ? <Check size={13} /> : <Copy size={13} />}
              <span>{copiedKey === 'group' ? '已复制群号' : '复制 QQ 群号'}</span>
            </button>
          </div>
          <div className="wl-mc-btn vanilla" aria-hidden="true">
            返回服务器列表
          </div>
        </div>
        <p className="wl-mc-preview-tip">
          上方两枚按钮为后续 PixelMC-Hub 客户端增强示意（可点击试手感）；未装增强的客户端仍可清晰查看 6 位码。
        </p>
      </div>
    </div>
  );
}

export function WhitelistWorkspace({ api, toast, setUnsaved, theme = 'dark', revision = '' }) {
  const [state, setState] = useState(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(null);

  const [tab, setTab] = useState('blocked'); // blocked | members | history | settings
  const [density, setDensity] = useState('comfortable');
  const [windowMode, setWindowMode] = useState('15m'); // 15m | 24h
  const [search, setSearch] = useState('');
  const debouncedQuery = useDebounced(search, 160);
  const [page, setPage] = useState(0);
  const [sort, setSort] = useState({ key: 'addedAt', direction: 'desc' });

  const [inlineNotes, setInlineNotes] = useState({});
  const [busyId, setBusyId] = useState('');

  const [manualOpen, setManualOpen] = useState(false);
  const [importOpen, setImportOpen] = useState(false);
  const [editMember, setEditMember] = useState(null);
  const [removeTarget, setRemoveTarget] = useState(null);
  const [removeKick, setRemoveKick] = useState(false);
  const [enableConfirm, setEnableConfirm] = useState(false);
  const [historyDetail, setHistoryDetail] = useState(null);

  const [draft, setDraft] = useState(null);
  const [savingSettings, setSavingSettings] = useState(false);

  const load = async (silent = false) => {
    if (!silent) setLoading(true);
    setError(null);
    try {
      const next = await api.getState();
      setState(next);
      setDraft(prev => prev ?? next.settings);
    } catch (err) {
      setError(err);
    } finally {
      if (!silent) setLoading(false);
    }
  };

  useEffect(() => {
    load(false);
  }, [api]);

  useEffect(() => {
    if (!revision) return;
    load(true);
  }, [revision]);

  useEffect(() => {
    setPage(0);
  }, [tab, debouncedQuery, windowMode, sort]);

  const dirty = useMemo(() => {
    if (!state || !draft) return false;
    return JSON.stringify(draft) !== JSON.stringify(state.settings);
  }, [state, draft]);

  useEffect(() => {
    setUnsaved?.(dirty);
    return () => setUnsaved?.(false);
  }, [dirty, setUnsaved]);

  const now = Date.now();
  const activeBlocked = useMemo(
    () => (state?.recentBlocked || []).filter(item => !item.dismissed && item.expiresAt > now),
    [state, now],
  );

  const visibleBlocked = useMemo(() => {
    const raw = (state?.recentBlocked || []).filter(item => {
      if (item.dismissed) return false;
      if (windowMode === '15m') return item.expiresAt > now;
      return true;
    });
    const q = debouncedQuery.trim();
    if (!q) return raw;
    const qLower = q.toLowerCase();
    const qCode = normalizeCode(q);
    return raw.filter(item => {
      if (item.name.toLowerCase().includes(qLower)) return true;
      if (item.id.toLowerCase().includes(qLower)) return true;
      if (qCode && normalizeCode(item.code).includes(qCode)) return true;
      return false;
    });
  }, [state, windowMode, debouncedQuery, now]);

  const filteredMembers = useMemo(() => {
    const list = [...(state?.members || [])];
    const q = debouncedQuery.trim().toLowerCase();
    const matched = q
      ? list.filter(
          m =>
            m.name.toLowerCase().includes(q) ||
            m.id.toLowerCase().includes(q) ||
            (m.note || '').toLowerCase().includes(q),
        )
      : list;
    const dir = sort.direction === 'asc' ? 1 : -1;
    matched.sort((a, b) => {
      if (sort.key === 'name') {
        if (a.online !== b.online) return a.online ? -1 : 1;
        return a.name.localeCompare(b.name, 'zh-CN') * dir;
      }
      const av = a.addedAt || 0;
      const bv = b.addedAt || 0;
      if (av !== bv) return (av - bv) * dir;
      return a.name.localeCompare(b.name, 'zh-CN');
    });
    return matched;
  }, [state, debouncedQuery, sort]);

  const filteredHistory = useMemo(() => {
    const list = state?.history || [];
    const q = debouncedQuery.trim().toLowerCase();
    if (!q) return list;
    return list.filter(
      h =>
        (h.targetName || '').toLowerCase().includes(q) ||
        (h.detail || '').toLowerCase().includes(q) ||
        (h.actor || '').toLowerCase().includes(q) ||
        (ACTION_LABELS[h.action] || h.action).includes(q),
    );
  }, [state, debouncedQuery]);

  const pageSize = 20;
  const pageBlocked = visibleBlocked.slice(page * pageSize, (page + 1) * pageSize);
  const pageMembers = filteredMembers.slice(page * pageSize, (page + 1) * pageSize);
  const pageHistory = filteredHistory.slice(page * pageSize, (page + 1) * pageSize);

  const applyNewState = next => {
    setState(next);
    if (!dirty) setDraft(next.settings);
  };

  const approveBlocked = async item => {
    setBusyId(item.id);
    try {
      const note = (inlineNotes[item.id] || '').trim();
      const next = await api.approveBlocked({ playerId: item.id, code: item.code, note });
      applyNewState(next);
      setInlineNotes(prev => {
        const copy = { ...prev };
        delete copy[item.id];
        return copy;
      });
      toast?.(`已通过 ${item.name}（${item.code}），实时同步至游戏服`);
    } catch (err) {
      toast?.(err?.message || '操作失败');
    } finally {
      setBusyId('');
    }
  };

  const dismissBlocked = async item => {
    setBusyId(item.id);
    try {
      const next = await api.dismissBlocked({ playerId: item.id });
      applyNewState(next);
      toast?.(`已忽略 ${item.name} 的本次拦截记录`);
    } catch (err) {
      toast?.(err?.message || '操作失败');
    } finally {
      setBusyId('');
    }
  };

  const toggleWhitelistQuick = async targetEnabled => {
    if (targetEnabled && !(state?.members?.length > 0)) {
      setEnableConfirm(true);
      return;
    }
    try {
      const next = await api.toggleEnabled(targetEnabled);
      setState(next);
      setDraft(prev => (prev ? { ...prev, enabled: next.settings.enabled } : next.settings));
      toast?.(targetEnabled ? '已开启本服白名单保护，实时生效' : '已关闭本服白名单保护');
    } catch (err) {
      toast?.(err?.message || '切换失败');
    }
  };

  const saveSettings = async event => {
    event?.preventDefault();
    if (!draft) return;
    const ttl = Number(draft.codeTtlMinutes);
    if (!Number.isInteger(ttl) || ttl < 1 || ttl > 120) {
      setError(new Error('核验码有效期须为 1–120 分钟的整数。'));
      return;
    }
    setSavingSettings(true);
    setError(null);
    try {
      const next = await api.saveSettings({ ...draft, codeTtlMinutes: ttl });
      setState(next);
      setDraft(next.settings);
      toast?.('白名单设置与拒登文案已保存，实时生效');
    } catch (err) {
      setError(err);
    } finally {
      setSavingSettings(false);
    }
  };

  const enabled = !!state?.settings?.enabled;

  return (
    <div className="titles-module whitelist-module" data-theme={theme} data-density={density}>
      <div className="view-bar">
        <div className="view-tabs" role="tablist" aria-label="白名单分区">
          <button
            role="tab"
            aria-selected={tab === 'blocked'}
            className={tab === 'blocked' ? 'active' : ''}
            onClick={() => setTab('blocked')}
          >
            最近拦截
            <small className="tab-count">{state ? activeBlocked.length : '—'}</small>
          </button>
          <button
            role="tab"
            aria-selected={tab === 'members'}
            className={tab === 'members' ? 'active' : ''}
            onClick={() => setTab('members')}
          >
            白名单成员
            <small className="tab-count">{state ? state.members.length : '—'}</small>
          </button>
          <button
            role="tab"
            aria-selected={tab === 'history'}
            className={tab === 'history' ? 'active' : ''}
            onClick={() => setTab('history')}
          >
            操作记录
            <small className="tab-count">{state ? state.history.length : '—'}</small>
          </button>
          <button
            role="tab"
            aria-selected={tab === 'settings'}
            className={tab === 'settings' ? 'active' : ''}
            onClick={() => setTab('settings')}
          >
            拒登文案与设置
          </button>
        </div>

        <div className="view-actions">
          <button
            type="button"
            className={`wl-status-chip ${enabled ? 'is-on' : ''}`}
            title="点击快速切换当前实例白名单总开关"
            onClick={() => toggleWhitelistQuick(!enabled)}
            disabled={!state}
          >
            <span className={`status-dot ${enabled ? 'online' : ''}`} />
            <span>{enabled ? '白名单已开启' : '白名单已关闭'}</span>
          </button>
          <button
            type="button"
            className="button secondary"
            onClick={() => setImportOpen(true)}
            disabled={!state}
          >
            <DownloadSimple size={14} />
            <span>导入历史玩家</span>
          </button>
          <button
            type="button"
            className="button primary create-button"
            onClick={() => setManualOpen(true)}
            disabled={!state}
          >
            <Plus size={14} />
            <span>手动添加</span>
          </button>
        </div>
      </div>

      <ErrorNotice error={error} retry={load} />

      {tab === 'blocked' && (
        <>
          <div className="content-area">
            <div className="list-search-row">
              <MagnifyingGlass size={15} />
              <input
                aria-label="搜索核验码或玩家"
                placeholder="输入 6 位核验码（自动忽略大小写与横杠）、玩家名或 UUID…"
                value={search}
                onChange={e => setSearch(e.target.value)}
              />
              <div className="wl-search-tools">
                <div className="wl-window-toggle" role="group" aria-label="拦截时间范围">
                  <button
                    type="button"
                    className={windowMode === '15m' ? 'active' : ''}
                    onClick={() => setWindowMode('15m')}
                  >
                    近 15 分钟
                  </button>
                  <button
                    type="button"
                    className={windowMode === '24h' ? 'active' : ''}
                    onClick={() => setWindowMode('24h')}
                  >
                    近 24 小时
                  </button>
                </div>
                <button
                  type="button"
                  className="wl-density-btn"
                  aria-pressed={density === 'compact'}
                  onClick={() => setDensity(d => (d === 'compact' ? 'comfortable' : 'compact'))}
                >
                  {density === 'compact' ? <ListDashes size={14} /> : <Rows size={14} />}
                  <span>{density === 'compact' ? '紧凑' : '舒适'}</span>
                </button>
              </div>
            </div>

            <div className="table-heading wl-blocked-grid">
              <span>玩家</span>
              <span>核验码</span>
              <span>拦截时间</span>
              <span>快捷备注</span>
              <span style={{ justifyContent: 'flex-end' }}>操作</span>
            </div>

            <div className="scrolling-rows">
              {pageBlocked.map(item => {
                const expired = item.expiresAt <= now;
                const mins = remainMinutes(item.expiresAt, now);
                return (
                  <div className="wl-blocked-row wl-blocked-grid" key={item.id}>
                    <div className="wl-player-cell">
                      <PlayerAvatar player={{ id: item.id, name: item.name }} />
                      <span className="wl-player-id">
                        <span className="wl-player-name">{item.name}</span>
                        <small className="mono wl-player-uuid" title={item.id}>
                          {item.id}
                        </small>
                      </span>
                    </div>

                    <div className="wl-code-cell">
                      <span className={`wl-code-badge ${expired ? 'is-expired' : ''}`}>{item.code}</span>
                      <span className="wl-code-ttl">{expired ? '已过期（仍可核对放行）' : `剩余约 ${mins} 分钟`}</span>
                    </div>

                    <time className="wl-time">{formatDateTime(item.blockedAt)}</time>

                    <input
                      className="wl-inline-note"
                      aria-label={`为 ${item.name} 填写备注`}
                      maxLength={120}
                      placeholder="备注：QQ / 抖音昵称（选填）"
                      value={inlineNotes[item.id] ?? ''}
                      onChange={e => setInlineNotes(prev => ({ ...prev, [item.id]: e.target.value }))}
                      disabled={busyId === item.id}
                    />

                    <div className="wl-row-actions">
                      <button
                        type="button"
                        className="button primary"
                        disabled={busyId === item.id}
                        onClick={() => approveBlocked(item)}
                      >
                        <Check size={13} />
                        通过
                      </button>
                      <button
                        type="button"
                        className="button quiet"
                        disabled={busyId === item.id}
                        onClick={() => dismissBlocked(item)}
                      >
                        忽略
                      </button>
                    </div>
                  </div>
                );
              })}

              {!loading && !pageBlocked.length && (
                <Empty
                  icon={ShieldCheck}
                  title={debouncedQuery ? '没有匹配的拦截记录' : '近期暂无被拦截的新人'}
                >
                  {debouncedQuery
                    ? '尝试缩短关键词，或切换为「近 24 小时」范围查看。'
                    : '当未在白名单的玩家尝试进服时，这里会实时显示其头像与 6 位核验码，点击「通过」即可秒放行。'}
                </Empty>
              )}
              {loading && <div className="inline-loading">正在刷新拦截列表…</div>}
            </div>
          </div>
          <Pagination page={page} size={pageSize} total={visibleBlocked.length} onPage={setPage}>
            核验码不区分大小写与横杠 · 通过后无需重启游戏服
          </Pagination>
        </>
      )}

      {tab === 'members' && (
        <>
          <div className="content-area">
            <div className="list-search-row">
              <MagnifyingGlass size={15} />
              <input
                aria-label="搜索白名单成员"
                placeholder="搜索玩家名、UUID 或备注…"
                value={search}
                onChange={e => setSearch(e.target.value)}
              />
              <div className="wl-search-tools">
                <button
                  type="button"
                  className="wl-density-btn"
                  aria-pressed={density === 'compact'}
                  onClick={() => setDensity(d => (d === 'compact' ? 'comfortable' : 'compact'))}
                >
                  {density === 'compact' ? <ListDashes size={14} /> : <Rows size={14} />}
                  <span>{density === 'compact' ? '紧凑' : '舒适'}</span>
                </button>
              </div>
            </div>

            <div className="table-heading wl-member-grid">
              <span>
                <SortLabel label="玩家" field="name" sort={sort} onChange={setSort} />
              </span>
              <span>备注</span>
              <span>加入方式</span>
              <span>
                <SortLabel label="加入时间" field="addedAt" sort={sort} onChange={setSort} />
              </span>
              <span style={{ justifyContent: 'flex-end' }}>操作</span>
            </div>

            <div className="scrolling-rows">
              {pageMembers.map(member => (
                <div className="wl-member-row wl-member-grid" key={member.id}>
                  <div className="wl-player-cell">
                    <PlayerAvatar player={{ id: member.id, name: member.name }} />
                    <span className="wl-player-id">
                      <span className="wl-player-name">
                        <span
                          className={`status-dot ${member.online ? 'online' : ''}`}
                          aria-label={member.online ? '在线' : '离线'}
                        />
                        {member.name}
                      </span>
                      <small className="mono wl-player-uuid" title={member.id}>
                        {member.id}
                      </small>
                    </span>
                  </div>

                  <span className="wl-note-cell" title={member.note || ''}>
                    {member.note || <span className="muted">未填备注</span>}
                  </span>

                  <span className="wl-source-cell">{sourceText(member)}</span>

                  <time className="wl-time">{formatDateTime(member.addedAt)}</time>

                  <div className="wl-row-actions">
                    <button type="button" className="button quiet" onClick={() => setEditMember(member)}>
                      备注
                    </button>
                    <button
                      type="button"
                      className="button quiet danger-text"
                      onClick={() => {
                        setRemoveTarget(member);
                        setRemoveKick(false);
                      }}
                    >
                      移除
                    </button>
                  </div>
                </div>
              ))}

              {!loading && !pageMembers.length && (
                <Empty icon={UserPlus} title={debouncedQuery ? '没有匹配的白名单成员' : '白名单暂无成员'}>
                  {debouncedQuery
                    ? '请调整搜索关键词。'
                    : '可点击右上角「导入历史玩家」从现有老玩家中勾选，或通过「最近拦截」一键放行。'}
                </Empty>
              )}
            </div>
          </div>
          <Pagination page={page} size={pageSize} total={filteredMembers.length} onPage={setPage}>
            全平台共用名单 · 换包（如香草纪元 2.8）自动沿用
          </Pagination>
        </>
      )}

      {tab === 'history' && (
        <>
          <div className="content-area">
            <div className="list-search-row">
              <MagnifyingGlass size={15} />
              <input
                aria-label="搜索白名单操作记录"
                placeholder="搜索玩家、操作类型、备注或操作人…"
                value={search}
                onChange={e => setSearch(e.target.value)}
              />
            </div>

            <div className="table-heading history-grid">
              <span>操作</span>
              <span>对象与详情</span>
              <span>操作人</span>
              <span>时间</span>
            </div>

            <div className="scrolling-rows">
              {pageHistory.map(row => (
                <button
                  type="button"
                  className="history-row history-grid"
                  key={row.id}
                  onClick={() => setHistoryDetail(row)}
                >
                  <span
                    className={
                      'history-action ' + (['REMOVE', 'REMOVE_KICK'].includes(row.action) ? 'danger-text' : '')
                    }
                  >
                    <ClockCounterClockwise size={16} aria-hidden="true" />
                    {ACTION_LABELS[row.action] || row.action}
                  </span>
                  <span className="history-target">
                    <strong>{row.targetName || '白名单配置'}</strong>
                    <small title={row.detail}>{row.detail || '—'}</small>
                  </span>
                  <span>{row.actor || '管理员'}</span>
                  <time>{formatDateTime(row.at)}</time>
                </button>
              ))}
              {!loading && !pageHistory.length && (
                <Empty icon={ClockCounterClockwise} title="暂无匹配的操作记录">
                  每次通过、移除、修改备注或切换开关都会自动记录。
                </Empty>
              )}
            </div>
          </div>
          <Pagination page={page} size={pageSize} total={filteredHistory.length} onPage={setPage}>
            固定按时间最新在前 · 点击可查看详情
          </Pagination>
        </>
      )}

      {tab === 'settings' && draft && (
        <div className="settings-scroll">
          <form className="settings-content" onSubmit={saveSettings}>
            <fieldset disabled={savingSettings}>
              <div className="settings-layout">
                <div>
                  <section className="settings-section">
                    <h2>准入开关与核验码</h2>
                    <p className="section-description">
                      白名单成员跨整合包共用；此开关仅控制当前服务器实例是否拦截未登记玩家。游戏服登录校验优先走本地内存，不因网页重启阻断进服。
                    </p>
                    <div className="form-group">
                      <Switch
                        label="启用当前实例白名单"
                        description="开启后仅白名单内 UUID 允许进服，其余玩家将看到右侧自定义拒登提示。"
                        value={draft.enabled}
                        onChange={v => setDraft(d => ({ ...d, enabled: v }))}
                      />
                      <Switch
                        label="拒登时附带 6 位核验码"
                        description="字母加数字（剔除 0/O/1/I/L），有效期内同玩家重连复用同一核验码。"
                        value={draft.codeEnabled}
                        onChange={v => setDraft(d => ({ ...d, codeEnabled: v }))}
                      />
                      <div className="form-columns">
                        <label>
                          QQ 群号（{'{group}'}）
                          <input
                            maxLength={32}
                            placeholder="填写服务器 QQ 群号"
                            value={draft.qqGroup}
                            onChange={e => setDraft(d => ({ ...d, qqGroup: e.target.value }))}
                          />
                        </label>
                        <label>
                          核验码有效期（分钟）
                          <input
                            type="number"
                            min="1"
                            max="120"
                            step="1"
                            required
                            value={draft.codeTtlMinutes}
                            onChange={e => setDraft(d => ({ ...d, codeTtlMinutes: e.target.value }))}
                          />
                        </label>
                      </div>
                    </div>
                  </section>

                  <section className="settings-section">
                    <h2>拒登提示文案</h2>
                    <p className="section-description">
                      支持自由选色、渐变与粗体，并可通过下方占位符插入玩家名、核验码与 QQ 群号。保存后实时下发游戏服。
                    </p>
                    <MessageEditor
                      label="拒登文案内容"
                      scope="whitelist"
                      value={draft.disconnectMessage}
                      onChange={val => setDraft(d => ({ ...d, disconnectMessage: val }))}
                      values={{
                        player: 'Steve',
                        code: 'K7M-429',
                        group: draft.qqGroup || '123456789',
                        ttl: String(draft.codeTtlMinutes || 15),
                        uuid: '069a79f4-44e9-4726-a5be-fca90e38aaf5',
                      }}
                    />
                  </section>
                </div>

                <aside className="settings-preview">
                  <DisconnectScreenPreview
                    template={draft.disconnectMessage}
                    qqGroup={draft.qqGroup}
                    codeEnabled={draft.codeEnabled}
                    codeTtlMinutes={draft.codeTtlMinutes}
                  />
                </aside>
              </div>

              <div className="settings-save">
                <span>{dirty ? '有未保存的修改' : '当前设置已保存'}</span>
                <button
                  type="button"
                  className="button quiet"
                  onClick={() => setDraft(d => ({ ...d, disconnectMessage: DEFAULT_WHITELIST_TEMPLATE }))}
                >
                  恢复默认文案
                </button>
                <button type="submit" className="button primary" disabled={!dirty || savingSettings}>
                  {savingSettings ? '正在保存…' : '保存设置'}
                </button>
              </div>
            </fieldset>
          </form>
        </div>
      )}

      {manualOpen && (
        <ManualAddModal
          close={() => setManualOpen(false)}
          onSubmit={async payload => {
            const next = await api.addManual(payload);
            applyNewState(next);
            toast?.(`已将 ${payload.identifier} 加入白名单并同步至游戏服`);
          }}
        />
      )}

      {importOpen && state && (
        <HistoryImportModal
          candidates={state.historyCandidates || []}
          close={() => setImportOpen(false)}
          onSubmit={async payload => {
            const next = await api.importHistory(payload);
            applyNewState(next);
            toast?.(`已导入 ${payload.playerIds.length} 名历史玩家至白名单`);
          }}
        />
      )}

      {editMember && (
        <EditNoteModal
          member={editMember}
          close={() => setEditMember(null)}
          onSubmit={async (playerId, note) => {
            const next = await api.updateNote({ playerId, note });
            applyNewState(next);
            toast?.(`已更新 ${editMember.name} 的备注`);
          }}
        />
      )}

      {removeTarget && (
        <Confirm
          title="移出白名单？"
          subtitle={removeTarget.name}
          danger
          label={removeKick ? '移出并立即踢出' : '确认移出'}
          cancel={() => setRemoveTarget(null)}
          confirm={async () => {
            const target = removeTarget;
            const kick = removeKick;
            const next = await api.removeMember({ playerId: target.id, kickIfOnline: kick });
            applyNewState(next);
            setRemoveTarget(null);
            toast?.(kick ? `已将 ${target.name} 移出白名单并踢出服务器` : `已将 ${target.name} 移出白名单`);
          }}
        >
          <p>
            将把 <strong>{removeTarget.name}</strong>（<span className="mono">{removeTarget.id}</span>
            ）从全平台白名单中移出。默认仅禁止下次登录，不影响其存档或称号数据。
          </p>
          <label className="wl-kick-checkbox">
            <input type="checkbox" checked={removeKick} onChange={e => setRemoveKick(e.target.checked)} />
            <span>
              若该玩家当前在线，<strong>同时立即踢出服务器</strong>
              {removeTarget.online ? '（该玩家目前在线）' : '（该玩家当前离线）'}
            </span>
          </label>
        </Confirm>
      )}

      {enableConfirm && (
        <Confirm
          title="当前白名单为空，确认开启？"
          subtitle="安全提醒"
          danger
          label="仍要开启"
          cancel={() => setEnableConfirm(false)}
          confirm={async () => {
            setEnableConfirm(false);
            const next = await api.toggleEnabled(true);
            setState(next);
            setDraft(prev => (prev ? { ...prev, enabled: true } : next.settings));
            toast?.('已开启白名单保护');
          }}
        >
          <p>
            当前白名单内没有任何玩家。建议先点击右上角「导入历史玩家」勾选老玩家，再开启白名单，以免将熟人拦截在门外。
          </p>
        </Confirm>
      )}

      {historyDetail && (
        <Modal
          title={ACTION_LABELS[historyDetail.action] || historyDetail.action}
          subtitle={`操作记录 / #${historyDetail.id}`}
          drawer={false}
          close={() => setHistoryDetail(null)}
          footer={
            <button className="button secondary" onClick={() => setHistoryDetail(null)}>
              关闭
            </button>
          }
        >
          <div className="editor-body">
            <dl className="detail-list full-details">
              <div>
                <dt>时间</dt>
                <dd>{formatDateTime(historyDetail.at)}</dd>
              </div>
              <div>
                <dt>操作人</dt>
                <dd>{historyDetail.actor || '管理员'}</dd>
              </div>
              <div>
                <dt>目标对象</dt>
                <dd>
                  {historyDetail.targetName || '白名单配置'}
                  {historyDetail.targetId && <small className="mono">{historyDetail.targetId}</small>}
                </dd>
              </div>
              <div>
                <dt>变更说明</dt>
                <dd className="preserve-lines">{historyDetail.detail || '—'}</dd>
              </div>
            </dl>
          </div>
        </Modal>
      )}
    </div>
  );
}
