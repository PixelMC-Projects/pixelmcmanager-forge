import React, { useMemo, useState } from 'react';
import { ArrowRight, Moon, PuzzlePiece, SlidersHorizontal, Stack, Sun } from '@phosphor-icons/react';
import { Toggle } from './App';
import { Performance } from './Performance';
import { WorldView } from './WorldView';
import { PlayerRoster } from './PlayerRoster';
import { Archives } from './Archives';
import { Management, initialManagement } from './Management';
import { useRegisteredExtensions } from './extensionRegistry';
import { WENZHOU_ID } from './wenzhouRoutes';
import { WhitelistWorkspace } from './whitelist/WhitelistWorkspace';
import { createWhitelistApi } from './whitelist/api';

export function DetailView({ page, telemetry: t, preferences, setPreferences, navigate, inspect, toast, setUnsaved }) {
  const [management, setManagement] = useState(initialManagement);
  const whitelistApi = useMemo(() => createWhitelistApi(t.platform), [t.platform.instance, t.platform.archive]);

  if (page === 'performance') return <Performance telemetry={t} preferences={preferences} />;

  if (page === 'players') return <PlayerRoster telemetry={t} inspect={inspect} />;

  if (page === 'whitelist') {
    return (
      <WhitelistWorkspace
        api={whitelistApi}
        toast={toast}
        setUnsaved={setUnsaved}
        theme={preferences.theme}
        revision={t.platform?.value?.whitelistRevision || ''}
      />
    );
  }

  if (page === 'worlds') return <WorldView telemetry={t} />;

  if (page === 'packs') {
    return (
      <div className="detail-scroll">
        <div className="detail-inner system-settings">
          <Archives toast={toast} />
        </div>
      </div>
    );
  }

  if (page === 'management') {
    return (
      <Management
        telemetry={t}
        state={
          t.management
            ? {
                ...initialManagement,
                ...t.management,
                maintenance: t.management.maintenance?.state === 'ACTIVE',
                restart: t.management.restartStatus?.includes('已预约'),
                stop: t.management.stop
                  ? { kickAt: t.management.stop.kickTimeMillis, stopAt: t.management.stop.stopTimeMillis }
                  : null,
              }
            : management
        }
        setState={setManagement}
        toast={toast}
      />
    );
  }

  return <SettingsView preferences={preferences} setPreferences={setPreferences} navigate={navigate} />;
}

export function SettingsView({ preferences, setPreferences, navigate }) {
  const wenzhou = useRegisteredExtensions(preferences).find(extension => extension.id === WENZHOU_ID);

  return (
    <div className="detail-scroll">
      <div className="detail-inner system-settings settings-only-layout">
        <section className="data-panel settings-section-card">
          <header className="data-panel-heading">
            <div className="data-panel-label">
              <SlidersHorizontal size={17} />
              <h2>外观与偏好</h2>
            </div>
            <p>仅保存在当前浏览器，不影响服务器或其他管理员界面。</p>
          </header>
          <div className="settings-list">
            <div className="setting-row">
              <div>
                <strong>界面主题</strong>
                <p>在深色与浅色外观之间切换，所有插件工作区同步生效。</p>
              </div>
              <div className="theme-segment" aria-label="外观主题">
                <button
                  className={preferences.theme === 'dark' ? 'selected' : ''}
                  aria-pressed={preferences.theme === 'dark'}
                  onClick={() => setPreferences(p => ({ ...p, theme: 'dark' }))}
                >
                  <Moon size={14} />
                  深色
                </button>
                <button
                  className={preferences.theme === 'light' ? 'selected' : ''}
                  aria-pressed={preferences.theme === 'light'}
                  onClick={() => setPreferences(p => ({ ...p, theme: 'light' }))}
                >
                  <Sun size={14} />
                  浅色
                </button>
              </div>
            </div>
          </div>
        </section>

        <section className="data-panel settings-section-card">
          <header className="data-panel-heading">
            <div className="data-panel-label">
              <PuzzlePiece size={17} />
              <h2>侧栏扩展模块显示</h2>
            </div>
            <p>控制左侧「扩展模块」分组的显示；隐藏入口不会停用插件或影响数据保存。</p>
          </header>
          <div className="settings-module-grid">
            <Toggle
              label="称号管理（MemorialTitles）"
              description="跨包永久保留 · 管理称号档案、玩家收藏与首登发放。"
              checked={preferences.titles}
              change={value => setPreferences(p => ({ ...p, titles: value }))}
            />
            <Toggle
              label="抽签管理（DailyFortunes）"
              description="跨包永久保留 · 管理签文档案、概率配置与玩家签历。"
              checked={preferences.fortunes}
              change={value => setPreferences(p => ({ ...p, fortunes: value }))}
            />
            <Toggle
              label="手册管理（PlayerHub）"
              description="跨包名片/更新日志 + 按周目榜单 · 管理玩家手册展示。"
              checked={preferences.hub !== false}
              change={value => setPreferences(p => ({ ...p, hub: value }))}
            />
            {wenzhou && (
              <Toggle
                label="问舟AI（WenzhouAI）"
                description="跨包服务额度 + 随包知识图谱 · 管理权限、对话与模型。"
                checked={preferences[wenzhou.preference] !== false}
                change={value => setPreferences(p => ({ ...p, [wenzhou.preference]: value }))}
              />
            )}
          </div>
        </section>

        <section className="data-panel settings-redirect-card">
          <div className="settings-redirect-body">
            <span className="settings-redirect-icon">
              <Stack size={19} />
            </span>
            <div>
              <strong>整合包归档、换包指引与平台备份已独立为「周目与换包」</strong>
              <p>可直接在左侧导航进入，管理活动周目档案、查看各模块换包数据归属、导入旧统计或立即备份。</p>
            </div>
            <button type="button" className="button secondary" onClick={() => navigate('packs')}>
              前往周目与换包
              <ArrowRight size={13} />
            </button>
          </div>
        </section>
      </div>
    </div>
  );
}
