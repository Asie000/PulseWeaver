import { useEffect, useState } from 'react';
import { Activity, AlertTriangle, CheckCircle2, Coins, Filter, Newspaper, RefreshCw, Rss, Send, Zap } from 'lucide-react';
import { api, post } from '../api';
import type { PageKey, Row } from '../types';
import { Badge, Button, Card, Empty, statusTone, useToast, fmtTime } from '../components/ui';

export default function Dashboard({ navigate }: { navigate: (p: PageKey) => void }) {
  const [overview, setOverview] = useState<Row | null>(null);
  const [trends, setTrends] = useState<Row[]>([]);
  const [loading, setLoading] = useState(true);
  const [collecting, setCollecting] = useState(false);
  const toast = useToast();

  const load = async () => {
    try {
      const [o, t] = await Promise.all([api('/dashboard/overview'), api('/dashboard/trends?days=7')]);
      setOverview(o);
      setTrends(t || []);
    } catch (e: any) {
      toast(e.message, 'error');
    } finally {
      setLoading(false);
    }
  };

  useEffect(() => { load(); const timer = setInterval(load, 30000); return () => clearInterval(timer); }, []);

  const collectNow = async () => {
    setCollecting(true);
    try {
      const r = await post('/dashboard/collect-now');
      toast(`采集完成：成功源 ${r.okSources} 个，304 未更新 ${r.notModifiedSources} 个，失败 ${r.failedSources} 个，新入库文章 ${r.fetched ?? 0} 篇`);
      await load();
    } catch (e: any) { toast(e.message, 'error'); } finally { setCollecting(false); }
  };

  const resetCircuit = async (id: number) => {
    try { await post(`/sources/${id}/reset-circuit`); toast('已复位熔断状态'); load(); } catch (e: any) { toast(e.message, 'error'); }
  };

  if (loading || !overview) return <div className="py-24 text-center text-slate-400 text-sm">加载运营数据…</div>;

  const kpis = [
    { label: '今日采集文章', value: overview.todayArticles ?? 0, sub: `累计入库 ${overview.totalArticles ?? 0} 篇`, icon: Newspaper, color: 'bg-blue-50 text-blue-600' },
    { label: '确定性去重/过滤率', value: `${overview.dedupFilterRate ?? 0}%`, sub: `累计 URL 精确去重 ${overview.urlDedupTotal ?? 0} 次`, icon: Filter, color: 'bg-emerald-50 text-emerald-600' },
    { label: '今日新聚类事件', value: overview.newEventsToday ?? 0, sub: `活跃事件库共 ${overview.totalEvents ?? 0} 个`, icon: Activity, color: 'bg-indigo-50 text-indigo-600' },
    { label: '今日推送成功率', value: `${overview.pushSuccessRate ?? 100}%`, sub: `今日投递 ${overview.todayDeliveries ?? 0} 条记录`, icon: Send, color: 'bg-amber-50 text-amber-600' },
    { label: '今日 Token / 费用', value: `${(overview.todayTokens ?? 0).toLocaleString()}`, sub: `预估 ¥${overview.estimatedCost ?? 0} · 预算占用 ${overview.budgetUsagePercent ?? 0}%`, icon: Coins, color: 'bg-purple-50 text-purple-600' }
  ];

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-xl font-bold text-slate-900">总览仪表盘</h2>
          <p className="text-sm text-slate-500 mt-0.5">离线采集、聚类流水线与推送引擎实时运行概况</p>
        </div>
        <div className="flex items-center gap-2">
          <Button variant="outline" size="sm" onClick={load}><RefreshCw className="h-3.5 w-3.5" />刷新</Button>
          <Button size="sm" loading={collecting} onClick={collectNow}><Zap className="h-3.5 w-3.5" />立即采集全部信源</Button>
        </div>
      </div>

      <div className="grid grid-cols-2 md:grid-cols-3 xl:grid-cols-5 gap-4">
        {kpis.map((k, i) => (
          <div key={i} className="bg-white rounded-xl border border-slate-200/80 p-4 shadow-sm">
            <div className="flex items-center justify-between">
              <span className="text-xs font-medium text-slate-500">{k.label}</span>
              <span className={`p-1.5 rounded-lg ${k.color}`}><k.icon className="h-4 w-4" /></span>
            </div>
            <div className="mt-2 text-2xl font-bold text-slate-900 tracking-tight">{k.value}</div>
            <div className="mt-1 text-[11px] text-slate-500 line-clamp-1">{k.sub}</div>
          </div>
        ))}
      </div>

      <div className="grid grid-cols-1 lg:grid-cols-3 gap-5">
        <Card className="lg:col-span-2" title="近 7 天采集量与 Token 趋势" subtitle="柱状为入库文章数（含去重/噪音标记），折线为 Token 消耗"
          actions={<div className="flex items-center gap-3 text-xs text-slate-500"><span className="flex items-center gap-1"><i className="w-2.5 h-2.5 rounded-sm bg-indigo-500 inline-block" />文章</span><span className="flex items-center gap-1"><i className="w-2.5 h-2.5 rounded-full bg-emerald-500 inline-block" />Token</span></div>}>
          <TrendChart data={trends} />
        </Card>

        <Card title="通道与预算护栏" subtitle="机器人长连接与成本熔断状态">
          <div className="space-y-4">
            <div className="flex items-center justify-between rounded-lg bg-slate-50 px-3.5 py-3">
              <div>
                <div className="text-xs text-slate-500">飞书 WebSocket 长连接</div>
                <div className="font-semibold text-sm text-slate-800 mt-0.5">{overview.feishu?.enabled ? '已启用' : '未启用（使用 MOCK 本地投递）'}</div>
              </div>
              <Badge tone={statusTone(overview.feishu?.wsStatus)}>{overview.feishu?.wsStatus}</Badge>
            </div>
            <div className="flex items-center justify-between rounded-lg bg-slate-50 px-3.5 py-3">
              <div>
                <div className="text-xs text-slate-500">已注册动态定时任务</div>
                <div className="font-semibold text-sm text-slate-800 mt-0.5">{overview.activeJobs ?? 0} 个启用中</div>
              </div>
              <Button size="sm" variant="ghost" onClick={() => navigate('jobs')}>去配置</Button>
            </div>
            <div>
              <div className="flex justify-between text-xs text-slate-600 mb-1.5"><span>今日 Token 预算占用</span><span>{overview.budgetUsagePercent ?? 0}%</span></div>
              <div className="h-2 rounded-full bg-slate-100 overflow-hidden"><div className="h-full bg-indigo-500 rounded-full transition-all" style={{ width: `${Math.min(100, overview.budgetUsagePercent || 0)}%` }} /></div>
            </div>
            <div className="text-xs text-slate-500 leading-relaxed bg-blue-50/60 rounded-lg p-3">
              默认启用 MOCK 投递即可完整验证选品、拆卡、幂等与对话锚定；填入真实飞书凭证后可将推送任务通道切换为 FEISHU。
            </div>
          </div>
        </Card>
      </div>

      <div className="grid grid-cols-1 lg:grid-cols-3 gap-5">
        <Card title="最近 5 次推送投递" className="lg:col-span-2" actions={<Button variant="ghost" size="sm" onClick={() => navigate('jobs')}>查看全部</Button>}>
          {overview.recentDeliveries?.length ? (
            <div className="overflow-x-auto">
              <table className="w-full text-xs text-left">
                <thead><tr className="text-slate-400 border-b border-slate-100"><th className="pb-2 font-medium">任务 / 事件</th><th className="pb-2 font-medium">window_key</th><th className="pb-2 font-medium">状态</th><th className="pb-2 font-medium">投递时间</th></tr></thead>
                <tbody className="divide-y divide-slate-50">
                  {overview.recentDeliveries.map((d: Row) => (
                    <tr key={d.id}>
                      <td className="py-2.5 pr-3 max-w-[240px]"><div className="font-medium text-slate-700 truncate">{d.jobName || `任务 #${d.jobId}`}</div><div className="text-slate-500 truncate">{d.topicTitle}</div></td>
                      <td className="py-2.5 font-mono text-[11px] text-slate-500 max-w-[180px] truncate">{d.windowKey}</td>
                      <td className="py-2.5"><Badge tone={statusTone(d.status)}>{d.status}</Badge></td>
                      <td className="py-2.5 text-slate-500 whitespace-nowrap">{fmtTime(d.sentAt)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          ) : <Empty text="还没有推送记录，去「定时推送」点击立即试推" />}
        </Card>

        <Card title="异常 / 熔断信源" subtitle={`${overview.abnormalSources?.length || 0} 个信源需要关注`}>
          {overview.abnormalSources?.length ? (
            <div className="space-y-2.5">
              {overview.abnormalSources.map((s: Row) => (
                <div key={s.id} className="flex items-center justify-between gap-2 rounded-lg border border-rose-100 bg-rose-50/50 px-3 py-2.5">
                  <div className="min-w-0">
                    <div className="flex items-center gap-1.5 text-xs font-medium text-slate-800 truncate"><AlertTriangle className="h-3.5 w-3.5 text-rose-500 shrink-0" />{s.name}</div>
                    <div className="text-[11px] text-rose-600 mt-0.5">连续失败 {s.failCount} 次 · {s.status}</div>
                  </div>
                  <Button size="sm" variant="outline" onClick={() => resetCircuit(s.id)}>复位</Button>
                </div>
              ))}
            </div>
          ) : (
            <div className="py-8 text-center">
              <CheckCircle2 className="h-9 w-9 text-emerald-400 mx-auto" />
              <p className="text-xs text-slate-500 mt-2">所有启用中信源运行正常</p>
              <Button variant="ghost" size="sm" className="mt-2" onClick={() => navigate('sources')}><Rss className="h-3.5 w-3.5" />管理信源</Button>
            </div>
          )}
        </Card>
      </div>
    </div>
  );
}

function TrendChart({ data }: { data: Row[] }) {
  const W = 720, H = 210, padL = 34, padR = 34, padT = 18, padB = 30;
  const maxArt = Math.max(5, ...data.map(d => Number(d.articles) || 0));
  const maxTok = Math.max(10, ...data.map(d => Number(d.tokens) || 0));
  const innerW = W - padL - padR, innerH = H - padT - padB;
  const stepX = data.length ? innerW / data.length : innerW;
  const points = data.map((d, i) => {
    const x = padL + stepX * i + stepX / 2;
    const y = padT + innerH - (Number(d.tokens) / maxTok) * innerH;
    return `${x},${y}`;
  }).join(' ');

  return (
    <div className="w-full overflow-x-auto">
      <svg viewBox={`0 0 ${W} ${H}`} className="w-full min-w-[480px] h-[210px]">
        {[0, 0.5, 1].map(r => (
          <g key={r}>
            <line x1={padL} x2={W - padR} y1={padT + innerH * r} y2={padT + innerH * r} stroke="#f1f5f9" strokeDasharray="3 3" />
            <text x={padL - 6} y={padT + innerH * r + 3} textAnchor="end" fontSize="10" fill="#94a3b8">{Math.round(maxArt * (1 - r))}</text>
          </g>
        ))}
        {data.map((d, i) => {
          const barW = Math.min(28, stepX * 0.42);
          const bh = (Number(d.articles) / maxArt) * innerH;
          const x = padL + stepX * i + stepX / 2 - barW / 2;
          return (
            <g key={i}>
              <rect x={x} y={padT + innerH - bh} width={barW} height={Math.max(2, bh)} rx="4" fill="#6366f1" opacity="0.85"><title>{d.fullDate}: {d.articles} 篇</title></rect>
              <text x={padL + stepX * i + stepX / 2} y={H - 8} textAnchor="middle" fontSize="10" fill="#64748b">{d.date}</text>
            </g>
          );
        })}
        <polyline fill="none" stroke="#10b981" strokeWidth="2.5" points={points} />
        {data.map((d, i) => {
          const x = padL + stepX * i + stepX / 2;
          const y = padT + innerH - (Number(d.tokens) / maxTok) * innerH;
          return <circle key={i} cx={x} cy={y} r="3.5" fill="#fff" stroke="#10b981" strokeWidth="2"><title>{d.fullDate}: {d.tokens} tokens</title></circle>;
        })}
      </svg>
    </div>
  );
}
