import React, { useEffect, useState } from 'react';
import { Archive, BookBookmark, BookOpen, BookmarkSimple, CalendarDots, CaretDown, ChartLine, ClockCounterClockwise, Cube, FileText, GearSix, Globe, House, IdentificationCard, Moon, Scroll, ShieldCheck, SlidersHorizontal, Snowflake, Stack, Sun, Trophy, Users } from '@phosphor-icons/react';
import { PlayerAvatar } from './PlayerAvatar';
import { usePlatform } from './Platform';
import { PluginSubtitle } from './PluginSubtitle';
import { WENZHOU_ID, WENZHOU_LABEL, WENZHOU_NAME, WenzhouIcon, wenzhouRoutes } from './wenzhouRoutes';

const wenzhouNav = wenzhouRoutes.map(({ id, name, Icon }) => [id, name, Icon]);
const primary = [
  ['overview', '总览', House],
  ['performance', '性能', ChartLine],
  ['players', '玩家', Users],
  ['whitelist', '白名单', ShieldCheck],
  ['worlds', '世界与维度', Globe],
  ['management', '服务器管理', SlidersHorizontal],
  ['packs', '周目与换包', Stack],
];
const titleNav = [
  ['titles', '称号档案', BookmarkSimple],
  ['title-players', '玩家管理', Users],
  ['title-activity', '操作记录', ClockCounterClockwise],
  ['title-settings', '称号设置', GearSix],
];
const fortuneNav = [
  ['fortunes', '签文档案', Scroll],
  ['fortune-players', '玩家签历', CalendarDots],
  ['fortune-activity', '操作记录', ClockCounterClockwise],
  ['fortune-settings', '抽签设置', GearSix],
];
const hubNav = [
  ['hub-players', '玩家名片', IdentificationCard],
  ['hub-history', '旅途回忆录', Archive],
  ['hub-updates', '更新日志', FileText],
  ['hub-rankings', '玩家排行', Trophy],
  ['hub-newyear', '新岁活动', Snowflake],
  ['hub-settings', 'Hub设置', GearSix],
];

export function Sidebar({ page, navigate, preferences, setPreferences, closeMenu }) {
  const platform = usePlatform();
  const module = page === 'titles' || page.startsWith('title-')
    ? 'MemorialTitles'
    : page === 'fortunes' || page.startsWith('fortune-')
      ? 'DailyFortunes'
      : page.startsWith('hub-')
        ? 'PlayerHub'
        : wenzhouRoutes.some(route => route.id === page)
          ? WENZHOU_NAME
          : '';

  // Accordion state: collapsed by default on core pages, auto-syncs with active plugin module.
  const [openModule, setOpenModule] = useState(() => module);
  useEffect(() => {
    setOpenModule(module);
  }, [module]);

  const toggleModule = name => setOpenModule(current => (current === name ? '' : name));

  const item = ([id, name, Icon], child = false) => (
    <button
      key={id}
      className={`nav-item ${child ? 'nav-child' : ''} ${page === id ? 'selected' : ''}`}
      aria-label={name}
      aria-current={page === id ? 'page' : undefined}
      title={name}
      onClick={() => navigate(id)}
    >
      <Icon size={child ? 15 : 18} />
      <span>{name}</span>
    </button>
  );

  const moduleGroups = [
    preferences.titles && { name: 'MemorialTitles', label: '称号管理', Icon: BookBookmark, items: titleNav },
    preferences.fortunes && { name: 'DailyFortunes', label: '抽签管理', Icon: Scroll, items: fortuneNav },
    preferences.hub && { name: 'PlayerHub', label: '手册管理', Icon: BookOpen, items: hubNav },
    preferences[WENZHOU_ID] && { name: WENZHOU_NAME, label: WENZHOU_LABEL, Icon: WenzhouIcon, items: wenzhouNav },
  ].filter(Boolean);

  return (
    <aside className="sidebar" aria-label="主导航">
      <a
        className={'brand ' + (module ? 'has-module' : '')}
        href="#/overview"
        aria-label={'PixelMC Manager' + (module ? ' · ' + module : '')}
        onClick={e => {
          e.preventDefault();
          navigate('overview');
          closeMenu();
        }}
      >
        <Cube size={23} weight="duotone" />
        <span className="brand-copy">
          <span className="brand-name">PixelMC Manager</span>
          <PluginSubtitle name={module} />
        </span>
      </a>

      <nav>
        <div className="nav-section">
          <div className="nav-section-label" aria-hidden="true">服务器</div>
          <div className="nav-section-items">
            {primary.map(row => item(row))}
          </div>
        </div>

        {moduleGroups.length > 0 && (
          <div className="nav-section nav-section-modules">
            <div className="nav-section-label" aria-hidden="true">扩展模块</div>
            <div className="nav-section-items">
              {moduleGroups.map(({ name, label, Icon, items }) => {
                const open = openModule === name;
                const active = module === name;
                return (
                  <div className={`title-nav-group ${open ? 'is-open' : ''}`} key={name}>
                    <button
                      className={`nav-item module-nav ${active ? 'module-active' : ''}`}
                      aria-label={label}
                      aria-expanded={open}
                      title={label}
                      onClick={() => toggleModule(name)}
                    >
                      <Icon size={18} />
                      <span>{label}</span>
                      {active && !open && <span className="module-active-dot" aria-hidden="true" />}
                      <CaretDown size={13} className={'group-chevron ' + (open ? 'expanded' : '')} />
                    </button>
                    {open && (
                      <div className="title-subnavigation">
                        {items.map(row => item(row, true))}
                      </div>
                    )}
                  </div>
                );
              })}
            </div>
          </div>
        )}
      </nav>

      <div className="sidebar-bottom">
        {item(['settings', '系统设置', GearSix])}
        <button
          className="nav-item theme-toggle"
          aria-label={preferences.theme === 'dark' ? '切换浅色外观' : '切换深色外观'}
          title={preferences.theme === 'dark' ? '切换浅色外观' : '切换深色外观'}
          onClick={() => setPreferences(p => ({ ...p, theme: p.theme === 'dark' ? 'light' : 'dark' }))}
        >
          {preferences.theme === 'dark' ? <Moon size={18} /> : <Sun size={18} />}
          <span>{preferences.theme === 'dark' ? '深色外观' : '浅色外观'}</span>
          <span className="theme-keys">切换</span>
        </button>
        <button className="account" onClick={() => navigate('settings')} aria-label="管理员账户与设置">
          <PlayerAvatar player={{ id: platform.session.player, name: platform.session.username }} />
          <span>
            <strong>{platform.session.username}</strong>
            <small>管理员</small>
          </span>
          <CaretDown size={12} />
        </button>
      </div>
    </aside>
  );
}
