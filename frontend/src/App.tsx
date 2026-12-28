import { Component, useEffect, useState, type ReactNode } from 'react';
import { Activity, Clock, LayoutDashboard, LogOut, Radio, Rss, Settings as SettingsIcon, Workflow } from 'lucide-react';
import { api, getToken, post, setToken } from './api';
import type { PageKey } from './types';
import { Badge, Button, Field, ToastProvider, cn, inputCls, useToast } from './components/ui';
import Dashboard from './pages/Dashboard';
import Sources from './pages/Sources';
import PushJobs from './pages/PushJobs';
import Events from './pages/Events';
import Traces from './pages/Traces';
import Settings from './pages/Settings';

const NAV: Array<{ key: PageKey; label: string; sub: string; icon: any }> = [
  { key: 'dashboard', label: '总览仪表盘', sub: 'Overview', icon: LayoutDashboard },
  { key: 'sources', label: '信源管理', sub: 'Sources', icon: Rss },
  { key: 'jobs', label: '定时推送与策略', sub: 'Push Jobs', icon: Clock },
  { key: 'events', label: '事件库与时间线', sub: 'Events', icon: Workflow },
  { key: 'traces', label: 'Agent 轨迹与评测', sub: 'Traces & Eval', icon: Activity },
  { key: 'settings', label: '模型与系统设置', sub: 'Settings', icon: SettingsIcon }
];

function readHashPage(): PageKey {
  const h = window.location.hash.replace('#/', '').split('?')[0] as PageKey;
  return NAV.some(n => n.key === h) ? h : 'dashboard';
}

class ErrorBoundary extends Component<{ children: ReactNode }, { error: string | null }> {
  state: { error: string | null } = { error: null };

  static getDerivedStateFromError(err: unknown) {
    return { error: err instanceof Error ? err.message : String(err) };
  }

  render() {
    if (this.state.error) {
      return (
        <div className="min-h-screen flex items-center justify-center bg-slate-50 p-6">
          <div className="max-w-md w-full bg-white rounded-2xl border border-slate-200 p-6 text-center space-y-4 shadow-sm">
            <h2 className="text-lg font-semibold text-slate-900">页面渲染出现异常</h2>
            <p className="text-xs text-rose-600 break-all bg-rose-50 rounded-lg p-3">{this.state.error}</p>
            <button
              onClick={() => { this.setState({ error: null }); window.location.reload(); }}
              className="px-4 py-2 rounded-xl bg-indigo-600 text-white text-sm hover:bg-indigo-700"
            >刷新页面</button>
          </div>
        </div>
      );
    }
    return this.props.children;
  }
}

export default function App() {
  return (
    <ErrorBoundary>
      <ToastProvider>
        <Shell />
      </ToastProvider>
    </ErrorBoundary>
  );
}

function Shell() {
  const [loggedIn, setLoggedIn] = useState(!!getToken());
  const [checking, setChecking] = useState(!!getToken());
  const [page, setPage] = useState<PageKey>(readHashPage());
  const [username, setUsername] = useState('admin');
  const [pendingPinnedEvent, setPendingPinnedEvent] = useState<number | null>(null);
  const [pendingOpenEvent, setPendingOpenEvent] = useState<number | null>(null);
  const [agentSeed, setAgentSeed] = useState<{ eventId: number; prompt?: string; nonce: number } | null>(null);

  const openAgentForEvent = (eventId: number, mode?: 'ask' | 'compare') => {
    setPendingPinnedEvent(eventId);
    const prompt = mode === 'compare'
      ? '请对比当前锚定事件的各信源观点、事实侧重与分歧点'
      : mode === 'ask'
        ? '请基于当前锚定事件做深度解读：提炼核心事实、影响与后续关注点'
        : undefined;
    setAgentSeed({ eventId, prompt, nonce: Date.now() });
    navigate('traces');
  };

  useEffect(() => {
    const parseOpenParam = () => {
      const query = window.location.hash.split('?')[1] || '';
      const openId = new URLSearchParams(query).get('open');
      if (openId) { setPendingOpenEvent(Number(openId)); setPage('events'); }
      else setPendingOpenEvent(null);
    };
    parseOpenParam();
    const onHash = () => { setPage(readHashPage()); parseOpenParam(); };
    window.addEventListener('hashchange', onHash);
    const onUnauth = () => setLoggedIn(false);
    window.addEventListener('pw-unauthorized', onUnauth);
    return () => { window.removeEventListener('hashchange', onHash); window.removeEventListener('pw-unauthorized', onUnauth); };
  }, []);

  useEffect(() => {
    if (loggedIn && getToken()) {
      api('/auth/me').then(r => setUsername(r.username)).catch(() => {}).finally(() => setChecking(false));
    } else {
      setChecking(false);
    }
  }, [loggedIn]);

  const navigate = (p: PageKey) => {
    window.location.hash = `#/${p}`;
    setPage(p);
    if (p !== 'events') setPendingOpenEvent(null);
  };

  if (checking) return <div className="min-h-screen flex items-center justify-center text-sm text-slate-500">正在验证登录态…</div>;
  if (!loggedIn) return <LoginScreen onSuccess={() => setLoggedIn(true)} />;

  return (
    <div className="min-h-screen flex bg-slate-50">
      <aside className="w-60 shrink-0 bg-white border-r border-slate-200/80 flex flex-col fixed inset-y-0 left-0 z-20 hidden md:flex">
        <div className="px-5 py-5 border-b border-slate-100 flex items-center gap-3">
          <div className="w-9 h-9 rounded-xl bg-indigo-600 flex items-center justify-center text-white shadow-sm shadow-indigo-200"><Radio className="h-5 w-5" /></div>
          <div>
            <div className="font-bold text-slate-900 tracking-tight leading-tight">PulseWeaver</div>
            <div className="text-[11px] text-slate-400">AI 情报编织与推送引擎</div>
          </div>
        </div>
        <nav className="p-3 space-y-1 flex-1">
          {NAV.map(n => (
            <button key={n.key} onClick={() => navigate(n.key)} className={cn('w-full flex items-center gap-3 px-3 py-2.5 rounded-xl text-left transition-colors',
              page === n.key ? 'bg-indigo-50 text-indigo-700' : 'text-slate-600 hover:bg-slate-50 hover:text-slate-900')}>
              <n.icon className={cn('h-[18px] w-[18px]', page === n.key ? 'text-indigo-600' : 'text-slate-400')} />
              <div><div className="text-sm font-medium">{n.label}</div><div className="text-[10px] text-slate-400">{n.sub}</div></div>
            </button>
          ))}
        </nav>
        <div className="p-4 border-t border-slate-100">
          <div className="rounded-xl bg-slate-50 p-3 text-xs flex items-center justify-between">
            <div className="flex items-center gap-2"><span className="w-2 h-2 rounded-full bg-emerald-500" /><span className="font-medium text-slate-700">{username}</span></div>
            <button onClick={() => { setToken(null); setLoggedIn(false); }} className="text-slate-400 hover:text-rose-500" title="退出登录"><LogOut className="h-4 w-4" /></button>
          </div>
        </div>
      </aside>

      <div className="flex-1 md:pl-60 min-w-0">
        <header className="sticky top-0 z-10 bg-white/85 backdrop-blur border-b border-slate-200/70 px-4 md:px-8 py-3 flex items-center justify-between md:hidden">
          <div className="font-bold text-slate-900">PulseWeaver</div>
          <select className="rounded-lg border border-slate-300 px-2 py-1 text-xs" value={page} onChange={e => navigate(e.target.value as PageKey)}>
            {NAV.map(n => <option key={n.key} value={n.key}>{n.label}</option>)}
          </select>
        </header>
        <main className="p-4 md:p-8 max-w-[1480px] mx-auto">
          {page === 'dashboard' && <Dashboard navigate={navigate} />}
          {page === 'sources' && <Sources />}
          {page === 'jobs' && <PushJobs onAskEvent={openAgentForEvent} />}
          {page === 'events' && <Events initialOpenId={pendingOpenEvent} onAskEvent={(id) => openAgentForEvent(id)} />}
          {page === 'traces' && <Traces initialPinnedEventId={pendingPinnedEvent} seed={agentSeed} onSeedConsumed={() => setAgentSeed(null)} />}
          {page === 'settings' && <Settings />}
        </main>
      </div>
    </div>
  );
}

function LoginScreen({ onSuccess }: { onSuccess: () => void }) {
  const [username, setUsername] = useState('admin');
  const [password, setPassword] = useState('');
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState('');
  const toast = useToast();

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    setLoading(true); setError('');
    try {
      const r = await post('/auth/login', { username, password });
      setToken(r.token);
      toast('登录成功，欢迎回到 PulseWeaver');
      onSuccess();
    } catch (err: any) { setError(err.message || '登录失败'); } finally { setLoading(false); }
  };

  return (
    <div className="min-h-screen bg-gradient-to-br from-slate-50 via-indigo-50/40 to-blue-50 flex items-center justify-center p-4">
      <div className="w-full max-w-md bg-white rounded-3xl shadow-xl border border-white p-8 space-y-6">
        <div className="text-center space-y-3">
          <div className="w-14 h-14 rounded-2xl bg-indigo-600 text-white mx-auto flex items-center justify-center shadow-lg shadow-indigo-200"><Radio className="h-7 w-7" /></div>
          <div>
            <h1 className="text-2xl font-bold text-slate-900 tracking-tight">PulseWeaver</h1>
            <p className="text-sm text-slate-500 mt-1">情报运营台 · 调度控制中心 · Agent 调试面板</p>
          </div>
          <Badge tone="indigo">单管理员 JWT 鉴权</Badge>
        </div>
        <form onSubmit={submit} className="space-y-4">
          <Field label="管理员账号"><input className={inputCls} value={username} onChange={e => setUsername(e.target.value)} autoFocus /></Field>
          <Field label="密码"><input type="password" className={inputCls} value={password} onChange={e => setPassword(e.target.value)} placeholder="请输入管理员密码" /></Field>
          {error && <div className="text-xs text-rose-600 bg-rose-50 rounded-lg p-2.5">{error}</div>}
          <Button type="submit" loading={loading} className="w-full !py-2.5">登录管理后台</Button>
        </form>
        <p className="text-center text-[11px] text-slate-400 leading-relaxed">管理员账号与密码由部署环境变量 PULSE_ADMIN_USERNAME / PULSE_ADMIN_PASSWORD 配置，请勿在生产环境保留初始口令。</p>
      </div>
    </div>
  );
}
