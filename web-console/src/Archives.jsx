import React, { useEffect, useRef, useState } from 'react';
import { Archive, ArrowCounterClockwise, ArrowRight, CalendarBlank, CaretDown, CaretLeft, CaretRight, Check, Clock, Cube, Database, FileArrowUp, FileText, HardDrives, Info, ShieldCheck, Stack, StackSimple } from '@phosphor-icons/react';
import { usePlatform } from './Platform';
import { formatDate } from './telemetry';
import { request } from './transport';
import './settings.css';

function PanelHeader({ icon: Icon, title, description, children }) {
  return (
    <header className="data-panel-heading">
      <div className="data-panel-label">
        <Icon size={17} />
        <h2>{title}</h2>
      </div>
      {description && <p>{description}</p>}
      {children}
    </header>
  );
}

function InstanceSelect({ instances, value, change }) {
  const [open, setOpen] = useState(false);
  const ref = useRef(null);
  useEffect(() => {
    if (!open) return;
    const outside = e => { if (!ref.current?.contains(e.target)) setOpen(false); };
    const escape = e => {
      if (e.key === 'Escape') {
        setOpen(false);
        ref.current?.querySelector('button')?.focus();
      }
    };
    document.addEventListener('pointerdown', outside);
    document.addEventListener('keydown', escape);
    return () => {
      document.removeEventListener('pointerdown', outside);
      document.removeEventListener('keydown', escape);
    };
  }, [open]);

  if (instances.length < 2) {
    return (
      <span className="instance-chip">
        <Database size={13} />
        {instances[0]?.id || '尚无实例'}
      </span>
    );
  }
  return (
    <div className="data-instance-select" ref={ref}>
      <button
        className="instance-chip"
        type="button"
        aria-label="选择游戏实例"
        aria-expanded={open}
        onClick={() => setOpen(v => !v)}
      >
        <Database size={13} />
        {value}
        <CaretDown size={12} />
      </button>
      {open && (
        <div className="data-instance-options">
          {instances.map(i => (
            <button
              type="button"
              key={i.id}
              onClick={() => {
                change(i.id);
                setOpen(false);
              }}
            >
              {i.id}
              {i.id === value && <Check size={13} />}
            </button>
          ))}
        </div>
      )}
    </div>
  );
}

const civilDate = value => new Intl.DateTimeFormat('sv-SE', { timeZone: 'Asia/Shanghai' }).format(new Date(value));

const DATA_SCOPES = [
  {
    tone: 'durable',
    title: '跨包永久保留',
    subtitle: '平台统一库 · 换包不动',
    items: [
      ['白名单成员与核验审计', 'Whitelist'],
      ['管理员账号与权限', 'Manager'],
      ['称号档案与玩家收藏', 'MemorialTitles'],
      ['签文档案与玩家签历', 'DailyFortunes'],
      ['名片 · 回忆录 · 更新日志', 'PlayerHub'],
      ['问舟服务配置与额度', 'WenzhouAI'],
    ],
  },
  {
    tone: 'archive',
    title: '按周目自动隔离',
    subtitle: '归档后冻结为只读',
    items: [
      ['当前整合包活动档案', 'Archives'],
      ['玩家累计在线与登录明细', 'Manager'],
      ['周目在线与榜单统计', 'PlayerHub'],
      ['TPS / MSPT 短期性能曲线', '运行缓存'],
    ],
  },
  {
    tone: 'server',
    title: '随整合包替换',
    subtitle: '游戏服目录 · 逐项核对',
    items: [
      ['整合包 mods / config / world', '游戏目录'],
      ['自研模组矩阵与版本依赖', 'active.sha256'],
      ['AutoModpack 清单与排除项', '客户端同步'],
      ['问舟知识图谱 knowledge.db', '仅服务端'],
      ['桥接身份 bridge.json', '保留勿删'],
    ],
  },
];

export function Archives({ toast }) {
  const p = usePlatform();
  const [name, setName] = useState('');
  const [version, setVersion] = useState('');
  const [date, setDate] = useState(() => civilDate(Date.now()));
  const [busy, setBusy] = useState(false);
  const [preview, setPreview] = useState(null);
  const [fileName, setFileName] = useState('');
  const [historyPage, setHistoryPage] = useState(0);

  const current = p.value?.archives?.find(a => a.status === 'active');
  const instance = p.value?.instances?.find(i => i.id === p.instance);
  const archives = p.value?.archives || [];
  const pageCount = Math.max(1, Math.ceil(archives.length / 4));
  const page = Math.min(historyPage, pageCount - 1);
  const fileInput = useRef(null);

  useEffect(() => {
    setPreview(null);
    setFileName('');
    setHistoryPage(0);
    if (fileInput.current) fileInput.current.value = '';
  }, [p.instance, current?.id]);

  const action = async fn => {
    setBusy(true);
    try {
      await fn();
      p.refresh();
    } catch (e) {
      toast(e.message);
    } finally {
      setBusy(false);
    }
  };

  const importFile = e => {
    const file = e.target.files[0];
    e.target.value = '';
    if (!file) return;
    setPreview(null);
    setFileName(file.name);
    action(async () => {
      if (file.size > 8 * 1024 * 1024) throw new Error('文件超过 8 MiB');
      const data = JSON.parse(await file.text());
      const report = await request('/manager/import/preview', { archiveId: current.id, file: data });
      setPreview({ data, report, archive: current.id });
    });
  };

  const step1Badge = !current
    ? { tone: 'ready', label: '已完成归档' }
    : current.finalized
      ? { tone: 'ready', label: '可立即归档' }
      : { tone: 'neutral', label: '等待停服同步' };

  const step3Badge = !current
    ? (instance?.worldId ? { tone: 'ready', label: '可创建新档' } : { tone: 'warn', label: '等待游戏接入' })
    : { tone: 'neutral', label: '当前运行中' };

  const offsite = p.value?.offsiteBackup;

  return (
    <div className="data-settings">
      <div className="settings-group-heading">
        <div>
          <h2>整合包与周目档案</h2>
          <p>管理当前活动周目，或随时切换查看已归档的历史整合包统计。</p>
        </div>
        <div className="settings-heading-actions">
          {p.archive && (
            <button type="button" className="button secondary" onClick={() => p.chooseArchive('')}>
              <ArrowCounterClockwise size={13} />
              返回当前周目
            </button>
          )}
          <InstanceSelect instances={p.value?.instances || []} value={p.instance} change={p.chooseInstance} />
        </div>
      </div>

      <div className="pack-settings-grid">
        <section className="data-panel current-pack-panel">
          <PanelHeader icon={Cube} title="当前整合包">
            <span className={'data-badge ' + (current ? '' : 'neutral')}>{current ? '活动档案' : '等待建档'}</span>
          </PanelHeader>
          {current ? (
            <>
              <div className="active-pack-summary">
                <div className="pack-symbol">
                  <Cube size={27} weight="light" />
                </div>
                <div className="active-pack-copy">
                  <h3>
                    {current.name}
                    <span className="pack-version">{current.version || '未标注版本'}</span>
                  </h3>
                  <span>
                    <CalendarBlank size={14} />
                    {current.startedOn} 开始
                  </span>
                </div>
              </div>
              <p className="data-panel-description">
                当前游戏运行数据与在线时长持续写入此档案；顶部切换查看历史周目时，不会影响本季数据的实时归属。
              </p>
              <footer className="data-panel-footer archive-action">
                <span>
                  <Info size={14} />
                  {current.finalized ? '最终同步已完成，可以安全结束本季并归档。' : '正常停服并完成最终同步后可归档。'}
                </span>
                <button
                  className="button secondary"
                  disabled={busy || !current.finalized}
                  onClick={() => {
                    if (window.confirm('归档后本季统计将冻结为只读。确认已正常停服、完成最终同步，并结束本季？')) {
                      action(async () => {
                        await request('/manager/archive', { id: current.id });
                        p.chooseArchive(current.id);
                        toast('已归档当前整合包');
                      });
                    }
                  }}
                >
                  <Archive size={14} />
                  归档整合包
                </button>
              </footer>
            </>
          ) : (
            <form
              className="new-pack-form"
              onSubmit={e => {
                e.preventDefault();
                action(async () => {
                  await request('/manager/archives', {
                    instanceId: p.instance,
                    worldId: instance?.worldId,
                    name,
                    version,
                    startedOn: date,
                    active: true,
                  });
                  setName('');
                  setVersion('');
                  p.chooseArchive('');
                  toast('新周目整合包档案已建立');
                });
              }}
            >
              <label>
                整合包名称
                <input
                  required
                  maxLength={256}
                  placeholder="例如：香草纪元：食旅纪行"
                  value={name}
                  onChange={e => setName(e.target.value)}
                />
              </label>
              <div className="new-pack-fields">
                <label>
                  版本
                  <input
                    maxLength={128}
                    placeholder="例如：2.8.0"
                    value={version}
                    onChange={e => setVersion(e.target.value)}
                  />
                </label>
                <label>
                  开始日期
                  <input required type="date" value={date} onChange={e => setDate(e.target.value)} />
                </label>
              </div>
              <div className="new-pack-submit">
                <span>{instance?.worldId ? '桥接已接入，新数据将写入此周目档案。' : '新整合包启动并接通游戏桥接后即可创建。'}</span>
                <button className="button primary" disabled={busy || !instance?.worldId}>
                  创建整合包
                  <ArrowRight size={13} />
                </button>
              </div>
            </form>
          )}
        </section>

        <section className="data-panel pack-history-panel">
          <PanelHeader icon={Stack} title="历届整合包档案">
            <span className="data-count">{archives.length} 个档案</span>
          </PanelHeader>
          <div className="pack-history-list">
            {archives.slice(page * 4, page * 4 + 4).map(a => {
              const viewing = (a.status === 'active' && !p.archive) || p.archive === a.id;
              return (
                <div className={`pack-history-row ${viewing ? 'is-viewing' : ''}`} key={a.id}>
                  <span className="history-pack-symbol">
                    <Archive size={18} />
                  </span>
                  <div className="history-pack-copy">
                    <strong>
                      {a.name} <span>{a.version}</span>
                    </strong>
                    <small>
                      {a.startedOn}
                      {a.endedAt ? ' — ' + civilDate(a.endedAt) : ' 起'}
                    </small>
                  </div>
                  <span className={'data-badge ' + (a.status === 'active' ? '' : 'neutral')}>
                    {a.status === 'active' ? '当前' : a.status === 'archived' ? '已归档' : '待导入'}
                  </span>
                  <button
                    className="history-open"
                    aria-label={'查看' + a.name + '档案'}
                    title={viewing ? '当前正在查看' : '切换到此档案'}
                    onClick={() => p.chooseArchive(a.status === 'active' ? '' : a.id)}
                  >
                    <ArrowRight size={16} />
                  </button>
                </div>
              );
            })}
            {!archives.length && (
              <div className="data-empty">
                <Archive size={23} />
                <span>还没有整合包档案</span>
                <small>创建当前整合包后，历届周目记录都会保存在这里。</small>
              </div>
            )}
          </div>
          <footer className="data-panel-footer history-footer">
            <span>{p.archive ? '当前正在查看历史只读档案' : '历史档案只读，不影响当前实时同步'}</span>
            {pageCount > 1 && (
              <div className="data-pagination">
                <button
                  aria-label="上一页档案"
                  disabled={page === 0}
                  onClick={() => setHistoryPage(page - 1)}
                >
                  <CaretLeft size={13} />
                </button>
                <span>
                  {page + 1} / {pageCount}
                </span>
                <button
                  aria-label="下一页档案"
                  disabled={page === pageCount - 1}
                  onClick={() => setHistoryPage(page + 1)}
                >
                  <CaretRight size={13} />
                </button>
              </div>
            )}
          </footer>
        </section>
      </div>

      <div className="settings-group-heading maintenance-heading">
        <div>
          <h2>换包交接指南与数据归属</h2>
          <p>无论扩展模块增加多少，换包只需明确“网页归档 → 替换游戏目录 → 绑定新周目”三步，平台库数据始终跨包继承。</p>
        </div>
      </div>

      <div className="pack-flow-grid" aria-label="标准换包三步走">
        <article className="data-panel pack-step-card">
          <div className="pack-step-top">
            <span className="pack-step-index mono">01</span>
            <span className={`data-badge ${step1Badge.tone === 'ready' ? '' : 'neutral'}`}>{step1Badge.label}</span>
          </div>
          <h3>停服并归档旧周目</h3>
          <p>
            空服正常停服，确认最终同步完成后在上方点击「归档整合包」。若为同包小升级且保留原世界，可跳过归档直接备份。
          </p>
        </article>

        <article className="data-panel pack-step-card">
          <div className="pack-step-top">
            <span className="pack-step-index mono">02</span>
            <span className="data-badge neutral">不动平台库</span>
          </div>
          <h3>替换游戏服文件与图谱</h3>
          <p>
            保留 <code>bridge.json</code>、<code>server.properties</code> 与启动脚本；替换整合包目录、自研模组与 <code>knowledge.db</code>，核对版本依赖与排除项。
          </p>
        </article>

        <article className="data-panel pack-step-card">
          <div className="pack-step-top">
            <span className="pack-step-index mono">03</span>
            <span className={`data-badge ${step3Badge.tone === 'ready' ? '' : step3Badge.tone === 'warn' ? 'warning' : 'neutral'}`}>
              {step3Badge.label}
            </span>
          </div>
          <h3>开服并绑定新周目</h3>
          <p>
            确认数据库与网页容器健康后再启动游戏服；桥接连通后在上方填写新整合包名称与版本建档，时长与排行自动从新周目记起。
          </p>
        </article>
      </div>

      <section className="data-panel pack-scope-panel" aria-label="换包数据归属一览">
        <PanelHeader
          icon={StackSimple}
          title="各模块换包数据归属"
          description="一眼区分哪些资料自动跨整合包继承、哪些按周目冻结、哪些需要随游戏服目录替换。"
        />
        <div className="pack-scope-grid">
          {DATA_SCOPES.map(group => (
            <div className="pack-scope-col" key={group.title}>
              <div className="pack-scope-head">
                <span className={`scope-dot ${group.tone}`} aria-hidden="true" />
                <div>
                  <strong>{group.title}</strong>
                  <small>{group.subtitle}</small>
                </div>
              </div>
              <dl className="pack-scope-list">
                {group.items.map(([label, tag]) => (
                  <div key={label}>
                    <dt>{label}</dt>
                    <dd>{tag}</dd>
                  </div>
                ))}
              </dl>
            </div>
          ))}
        </div>
      </section>

      <div className="settings-group-heading maintenance-heading">
        <div>
          <h2>数据迁移与备份</h2>
          <p>导入早期存档统计，或手动触发一次平台数据库本地备份。</p>
        </div>
      </div>

      <div className="maintenance-settings-grid">
        <section className="data-panel migration-panel">
          <PanelHeader
            icon={FileArrowUp}
            title="导入旧统计"
            description="从旧存档导入玩家累计在线时长与登录次数。"
          />
          <div className="migration-source">
            <FileText size={16} />
            <span>
              player_stats.json
              <small>旧存档 / pixelmcmanager</small>
            </span>
            <span className="data-file-limit">JSON · 最大 8 MiB</span>
          </div>
          <p className="data-panel-description">
            仅限空的活动档案。保留原文件；已有数据不会叠加，也不会补造历史登录记录。
          </p>
          {preview && (
            <div className="migration-preview">
              <dl>
                <div>
                  <dt>玩家</dt>
                  <dd>{preview.report.players}</dd>
                </div>
                <div>
                  <dt>累计登录</dt>
                  <dd>{preview.report.joinCount}</dd>
                </div>
                <div>
                  <dt>导入状态</dt>
                  <dd>{preview.report.alreadyImported ? '已导入' : '待确认'}</dd>
                </div>
              </dl>
              <button
                className="button primary"
                disabled={busy || preview.report.alreadyImported || preview.archive !== current?.id}
                onClick={() =>
                  action(async () => {
                    await request('/manager/import/confirm', {
                      archiveId: preview.archive,
                      file: preview.data,
                      checksum: preview.report.checksum,
                    });
                    setPreview(null);
                    setFileName('');
                    toast('迁移完成');
                  })
                }
              >
                {preview.report.alreadyImported ? '无需重复导入' : '确认导入'}
              </button>
            </div>
          )}
          <footer className="data-panel-footer">
            <span className="import-filename" title={fileName}>
              {fileName || '先选择文件，预览后再确认导入'}
            </span>
            <input
              ref={fileInput}
              className="data-file-input"
              type="file"
              accept=".json,application/json"
              disabled={busy || !current}
              onChange={importFile}
            />
            <button
              className="button secondary"
              disabled={busy || !current}
              onClick={() => fileInput.current?.click()}
            >
              <FileArrowUp size={14} />
              {busy ? '正在处理…' : '选择文件'}
            </button>
          </footer>
        </section>

        <section className="data-panel retention-panel">
          <PanelHeader
            icon={ShieldCheck}
            title="保留与备份"
            description="性能数据定时清理，平台数据库与跨包资料长期保留。"
          />
          <dl className="retention-list">
            <div>
              <dt>
                <span className="retention-key" />
                TPS / MSPT 历史
              </dt>
              <dd>本次运行 · 12 小时</dd>
            </div>
            <div>
              <dt>
                <span className="retention-key" />
                长 Tick 记录
              </dt>
              <dd>本次运行 · 24 小时</dd>
            </div>
            <div>
              <dt>
                <span className="retention-key durable" />
                白名单、玩家、整合包与扩展资料
              </dt>
              <dd>长期保留</dd>
            </div>
            <div>
              <dt>
                <span className={`retention-key ${p.value?.lastBackup ? 'durable' : ''}`} />
                最近本地备份
              </dt>
              <dd>{p.value?.lastBackup ? formatDate(p.value.lastBackup) : '暂无记录'}</dd>
            </div>
            {offsite?.configured && (
              <div>
                <dt>
                  <span className={`retention-key ${offsite.healthy ? 'durable' : 'warn'}`} />
                  异地备份（Restic → OSS）
                </dt>
                <dd>{offsite.healthy ? '正常' : '需排查'}</dd>
              </div>
            )}
          </dl>
          <p className="data-panel-description backup-cadence">
            <Clock size={14} />
            每 12 小时自动备份，性能缓存与游戏世界不纳入；异地上传由独立限速任务定时执行。
          </p>
          <footer className="data-panel-footer">
            <span>
              <HardDrives size={14} />
              换包停服前建议手动备份一次
            </span>
            <button
              className="button secondary"
              disabled={busy}
              onClick={() =>
                action(async () => {
                  const r = await request('/manager/backup', {});
                  toast('本地备份完成：' + r.file);
                })
              }
            >
              <Database size={14} />
              {busy ? '正在备份…' : '立即备份'}
            </button>
          </footer>
        </section>
      </div>
    </div>
  );
}
