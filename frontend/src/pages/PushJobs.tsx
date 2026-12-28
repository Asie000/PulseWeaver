import { useEffect, useState } from 'react';
import { Clock, Eye, History, Pencil, Play, Plus, RotateCw, Send, SlidersHorizontal, Trash2 } from 'lucide-react';
import { api, del, post, put } from '../api';
import type { Row } from '../types';
import { Badge, Button, Card, Drawer, Empty, Field, InlineMd, MarkdownLite, Modal, Switch, cn, inputCls, statusTone, useToast, fmtTime } from '../components/ui';

const CATEGORIES = ['AI', '后端', '硬件', '财经', '安全', '其他'];
const PRESETS = [
  { label: '每天早报 08:30', cron: '0 30 8 * * ?' },
  { label: '每天晚报 21:00', cron: '0 0 21 * * ?' },
  { label: '工作日 09:00', cron: '0 0 9 ? * MON-FRI' },
  { label: '每 2 小时', cron: '0 0 0/2 * * ?' },
  { label: '周日 20:00', cron: '0 0 20 ? * SUN' }
];

function countdown(nextRunAt: number | null | undefined, nowMs: number) {
  if (!nextRunAt) return '事件驱动 / 未启用';
  const diff = nextRunAt - nowMs;
  if (diff <= 0) return '即将触发…';
  const h = Math.floor(diff / 3600000), m = Math.floor((diff % 3600000) / 60000), s = Math.floor((diff % 60000) / 1000);
  return h > 0 ? `${h}h ${m}m 后` : m > 0 ? `${m}m ${s}s 后` : `${s}s 后`;
}

export default function PushJobs({ onAskEvent }: { onAskEvent: (eventId: number, mode?: 'ask' | 'compare') => void }) {
  const [tab, setTab] = useState<'jobs' | 'history' | 'rules'>('jobs');
  const [jobs, setJobs] = useState<Row[]>([]);
  const [deliveries, setDeliveries] = useState<Row[]>([]);
  const [prefs, setPrefs] = useState<Row[]>([]);
  const [rules, setRules] = useState<Row>({ blacklistKeywords: [], specialKeywords: [], minContentLength: 60 });
  const [nowMs, setNowMs] = useState(Date.now());
  const [editorOpen, setEditorOpen] = useState(false);
  const [editing, setEditing] = useState<Row>({});
  const [cronInfo, setCronInfo] = useState<Row | null>(null);
  const [saving, setSaving] = useState(false);
  const [previewOpen, setPreviewOpen] = useState(false);
  const [preview, setPreview] = useState<Row | null>(null);
  const [previewLoading, setPreviewLoading] = useState(false);
  const [busyId, setBusyId] = useState<number | null>(null);
  const [jobFilter, setJobFilter] = useState('');
  const [statusFilter, setStatusFilter] = useState('');
  const [newKw, setNewKw] = useState('');
  const [newSpecial, setNewSpecial] = useState('');
  const [newPref, setNewPref] = useState({ dimension: 'TAG', targetKey: '', weight: 0.5, isBlocked: false });
  const toast = useToast();

  const loadJobs = () => api('/push-jobs').then(setJobs).catch(e => toast(e.message, 'error'));
  const loadDeliveries = () => api(`/push-deliveries?limit=150${jobFilter ? `&jobId=${jobFilter}` : ''}${statusFilter ? `&status=${statusFilter}` : ''}`).then(setDeliveries).catch(e => toast(e.message, 'error'));
  const loadRules = () => {
    api('/preferences').then(setPrefs).catch(() => {});
    api('/preferences/rules').then(setRules).catch(() => {});
  };

  useEffect(() => { loadJobs(); loadDeliveries(); loadRules(); const t = setInterval(() => { setNowMs(Date.now()); }, 1000); return () => clearInterval(t); }, []);
  useEffect(() => { if (tab === 'history') loadDeliveries(); }, [tab, jobFilter, statusFilter]);

  useEffect(() => {
    if (!editorOpen || editing.mode !== 'DIGEST') return;
    const timer = setTimeout(() => {
      post('/push-jobs/validate-cron', { cronExpr: editing.cronExpr || '' }).then(setCronInfo).catch(() => {});
    }, 300);
    return () => clearTimeout(timer);
  }, [editing.cronExpr, editorOpen, editing.mode]);

  const openCreate = () => {
    setEditing({ name: '', mode: 'DIGEST', cronExpr: '0 30 8 * * ?', channel: 'MOCK', targetId: 'mock_chat_default', topN: 6, dndRange: '23:00-07:30', enabled: true, filter: { minScore: 5, categories: [], keywords: [], lookbackHours: 24 } });
    setCronInfo(null);
    setEditorOpen(true);
  };
  const openEdit = (j: Row) => {
    setEditing({ ...j, filter: { minScore: 5, categories: [], keywords: [], lookbackHours: 24, ...(j.filter || {}) } });
    setCronInfo(null);
    setEditorOpen(true);
  };

  const saveJob = async () => {
    setSaving(true);
    try {
      const f = { ...editing.filter };
      f.keywords = typeof f.keywords === 'string' ? f.keywords.split(/[,，]/).map((s: string) => s.trim()).filter(Boolean) : (f.keywords || []);
      const body = { ...editing, filter: f, dndRange: editing.dndStart && editing.dndEnd ? `${editing.dndStart}-${editing.dndEnd}` : (editing.dndRange || null) };
      body.dndRange = editing.dndRange || '';
      if (editing.id) await put(`/push-jobs/${editing.id}`, body);
      else await post('/push-jobs', body);
      toast('任务已保存，调度器已零重启生效');
      setEditorOpen(false);
      loadJobs();
    } catch (e: any) { toast(e.message, 'error'); } finally { setSaving(false); }
  };

  const previewJob = async (j: Row) => {
    setPreviewOpen(true); setPreview(null); setPreviewLoading(true);
    try { setPreview(await post(`/push-jobs/${j.id}/preview`)); }
    catch (e: any) { toast(e.message, 'error'); setPreviewOpen(false); }
    finally { setPreviewLoading(false); }
  };

  const triggerNow = async (j: Row, force = false) => {
    setBusyId(j.id);
    try {
      const r = await post(`/push-jobs/${j.id}/trigger-now`, { force });
      if (r.skipped && !r.sentEvents) toast(`未发送：${r.reason || '无满足条件的新事件'}`, 'info');
      else toast(`投递完成：发送 ${r.sentCards} 张卡片 / ${r.sentEvents} 个事件，失败 ${r.failedEvents} 个（window_key: ${r.windowKey}）`, r.failedEvents ? 'error' : 'success');
      loadDeliveries(); loadJobs();
    } catch (e: any) { toast(e.message, 'error'); } finally { setBusyId(null); }
  };

  const saveRules = async (next: Row) => {
    try { setRules(await put('/preferences/rules', next)); toast('过滤与关注规则已保存'); } catch (e: any) { toast(e.message, 'error'); }
  };

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-xl font-bold text-slate-900">定时推送与策略中心</h2>
          <p className="text-sm text-slate-500 mt-0.5">动态 Cron 零重启调度、Digest/Breaking 双模式、幂等防重推与静默时段保护</p>
        </div>
        <Button size="sm" onClick={openCreate}><Plus className="h-4 w-4" />新建推送任务</Button>
      </div>

      <div className="flex items-center gap-1 border-b border-slate-200 overflow-x-auto">
        {[['jobs', '定时任务', Clock], ['history', '推送历史日志', History], ['rules', '过滤与偏好规则', SlidersHorizontal]].map(([k, label, Icon]: any) => (
          <button key={k} onClick={() => setTab(k)} className={cn('flex items-center gap-2 px-4 py-2.5 text-sm font-medium border-b-2 transition-colors -mb-px whitespace-nowrap',
            tab === k ? 'border-indigo-600 text-indigo-600' : 'border-transparent text-slate-500 hover:text-slate-800')}>
            <Icon className="h-4 w-4" />{label}
          </button>
        ))}
      </div>

      {tab === 'jobs' && (
        <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
          {jobs.map(j => (
            <div key={j.id} className={cn('bg-white rounded-xl border shadow-sm p-5 space-y-4', j.enabled ? 'border-slate-200/80' : 'border-slate-200 opacity-75')}>
              <div className="flex items-start justify-between gap-3">
                <div>
                  <div className="flex items-center gap-2 flex-wrap">
                    <span className="font-semibold text-slate-900">{j.name}</span>
                    <Badge tone={statusTone(j.mode)}>{j.mode === 'DIGEST' ? '定时简报' : '突发快讯'}</Badge>
                    {j.scheduledInMemory && <Badge tone="green">调度已挂载</Badge>}
                  </div>
                  <div className="text-xs text-slate-500 mt-1">推送目标：{j.channel} · <span className="font-mono">{j.targetId}</span></div>
                </div>
                <Switch checked={!!j.enabledBool || j.enabled === 1} onChange={(v) => post(`/push-jobs/${j.id}/toggle`, { enabled: v }).then(loadJobs).catch(e => toast(e.message, 'error'))} label={j.enabled ? '启用' : '暂停'} />
              </div>

              <div className="grid grid-cols-2 gap-3 rounded-xl bg-slate-50 p-3.5 text-xs">
                <div><span className="text-slate-400">Cron 表达式</span><div className="font-mono font-medium text-slate-800 mt-1">{j.mode === 'BREAKING' ? '事件驱动即时触发' : j.cronExpr}</div></div>
                <div><span className="text-slate-400">下次触发倒计时</span><div className="font-medium text-indigo-700 mt-1">{j.mode === 'BREAKING' ? '实时监听流水线' : countdown(j.nextRunAt, nowMs)}</div></div>
                <div><span className="text-slate-400">筛选与条数</span><div className="text-slate-700 mt-1">最低 {j.filter?.minScore ?? '-'} 分 · Top {j.topN} 条</div></div>
                <div><span className="text-slate-400">免打扰时段</span><div className="text-slate-700 mt-1">{j.dndRange || '无'}</div></div>
              </div>

              <div className="flex flex-wrap items-center justify-between gap-2">
                <div className="flex flex-wrap gap-2">
                  <Button size="sm" variant="outline" onClick={() => previewJob(j)}><Eye className="h-3.5 w-3.5" />预览卡片</Button>
                  <Button size="sm" loading={busyId === j.id} onClick={() => triggerNow(j)}><Send className="h-3.5 w-3.5" />立即试推</Button>
                  <Button size="sm" variant="ghost" title="忽略窗口幂等强制重发一次" loading={busyId === j.id} onClick={() => triggerNow(j, true)}><RotateCw className="h-3.5 w-3.5" />强制重推</Button>
                </div>
                <div className="flex items-center gap-1">
                  <Button size="sm" variant="ghost" onClick={() => openEdit(j)}><Pencil className="h-3.5 w-3.5" />编辑</Button>
                  <Button size="sm" variant="ghost" className="text-rose-500" onClick={() => { if (confirm(`确认删除推送任务「${j.name}」？`)) del(`/push-jobs/${j.id}`).then(() => { toast('已删除'); loadJobs(); }); }}><Trash2 className="h-3.5 w-3.5" /></Button>
                </div>
              </div>
            </div>
          ))}
        </div>
      )}

      {tab === 'history' && (
        <Card>
          <div className="flex flex-wrap gap-3 mb-4">
            <select className={`${inputCls} w-56`} value={jobFilter} onChange={e => setJobFilter(e.target.value)}>
              <option value="">全部推送任务</option>
              {jobs.map(j => <option key={j.id} value={j.id}>{j.name}</option>)}
            </select>
            <select className={`${inputCls} w-40`} value={statusFilter} onChange={e => setStatusFilter(e.target.value)}>
              <option value="">全部状态</option><option value="SENT">成功 SENT</option><option value="FAILED">失败 FAILED</option>
            </select>
            <Button size="sm" variant="outline" onClick={loadDeliveries}><RotateCw className="h-3.5 w-3.5" />刷新</Button>
          </div>
          {deliveries.length === 0 ? <Empty text="暂无投递日志" /> : (
            <div className="overflow-x-auto -mx-5 px-5">
              <table className="w-full text-xs text-left min-w-[980px]">
                <thead><tr className="text-slate-400 border-b border-slate-100"><th className="py-2 pr-3 font-medium">任务 / 事件</th><th className="py-2 px-2 font-medium">window_key</th><th className="py-2 px-2 font-medium">分包</th><th className="py-2 px-2 font-medium">状态 / 错误</th><th className="py-2 px-2 font-medium">耗时</th><th className="py-2 px-2 font-medium">时间</th><th className="py-2 font-medium text-right">操作</th></tr></thead>
                <tbody className="divide-y divide-slate-50">
                  {deliveries.map(d => (
                    <tr key={d.id} className="hover:bg-slate-50/60">
                      <td className="py-2.5 pr-3 max-w-[260px]"><div className="font-medium text-slate-800 truncate">{d.jobName || `#${d.jobId}`}</div><div className="text-slate-500 truncate">{d.topicTitle}</div></td>
                      <td className="py-2.5 px-2 font-mono text-[11px] text-slate-600 max-w-[200px] truncate" title={d.windowKey}>{d.windowKey}</td>
                      <td className="py-2.5 px-2">{d.batchIndex}/{d.batchTotal}</td>
                      <td className="py-2.5 px-2 max-w-[240px]"><Badge tone={statusTone(d.status)}>{d.status}</Badge>{d.errorMsg && <div className="text-rose-600 mt-1 line-clamp-2" title={d.errorMsg}>{d.errorMsg}</div>}</td>
                      <td className="py-2.5 px-2 text-slate-500">{d.durationMs} ms</td>
                      <td className="py-2.5 px-2 text-slate-500 whitespace-nowrap">{fmtTime(d.sentAt)}</td>
                      <td className="py-2.5 text-right"><Button size="sm" variant="outline" onClick={() => post(`/push-deliveries/${d.id}/retry`).then(r => { toast(`重推完成：成功 ${r.sentEvents}，失败 ${r.failedEvents}`, r.failedEvents ? 'error' : 'success'); loadDeliveries(); }).catch(e => toast(e.message, 'error'))}><RotateCw className="h-3 w-3" />重推</Button></td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </Card>
      )}

      {tab === 'rules' && (
        <div className="grid grid-cols-1 lg:grid-cols-2 gap-5">
          <Card title="全局黑名单与特别关注关键词" subtitle="黑名单在采集入库前拦截；特别关注关键词命中时提升价值分并触发突发快讯">
            <div className="space-y-5">
              <div>
                <div className="text-xs font-medium text-slate-700 mb-2">黑名单关键词</div>
                <div className="flex flex-wrap gap-2 mb-2">
                  {(rules.blacklistKeywords || []).map((k: string) => (
                    <span key={k} className="inline-flex items-center gap-1.5 rounded-full bg-rose-50 text-rose-700 px-2.5 py-1 text-xs">{k}<button onClick={() => saveRules({ ...rules, blacklistKeywords: rules.blacklistKeywords.filter((x: string) => x !== k) })} className="hover:text-rose-900">×</button></span>
                  ))}
                </div>
                <div className="flex gap-2"><input className={inputCls} placeholder="输入关键词后添加" value={newKw} onChange={e => setNewKw(e.target.value)} /><Button size="sm" variant="outline" onClick={() => { if (newKw.trim()) saveRules({ ...rules, blacklistKeywords: [...(rules.blacklistKeywords || []), newKw.trim()] }); setNewKw(''); }}>添加</Button></div>
              </div>
              <div>
                <div className="text-xs font-medium text-slate-700 mb-2">特别关注关键词</div>
                <div className="flex flex-wrap gap-2 mb-2">
                  {(rules.specialKeywords || []).map((k: string) => (
                    <span key={k} className="inline-flex items-center gap-1.5 rounded-full bg-amber-50 text-amber-700 px-2.5 py-1 text-xs">{k}<button onClick={() => saveRules({ ...rules, specialKeywords: rules.specialKeywords.filter((x: string) => x !== k) })} className="hover:text-amber-900">×</button></span>
                  ))}
                </div>
                <div className="flex gap-2"><input className={inputCls} placeholder="例如：重大漏洞 / 融资" value={newSpecial} onChange={e => setNewSpecial(e.target.value)} /><Button size="sm" variant="outline" onClick={() => { if (newSpecial.trim()) saveRules({ ...rules, specialKeywords: [...(rules.specialKeywords || []), newSpecial.trim()] }); setNewSpecial(''); }}>添加</Button></div>
              </div>
              <div className="flex items-center gap-3">
                <span className="text-xs font-medium text-slate-700 whitespace-nowrap">正文最小字数阈值</span>
                <input type="number" className={`${inputCls} w-28`} value={rules.minContentLength ?? 60} onChange={e => setRules({ ...rules, minContentLength: Number(e.target.value) })} />
                <Button size="sm" onClick={() => saveRules(rules)}>保存规则</Button>
              </div>
            </div>
          </Card>

          <Card title="用户偏好与隐式学习权重" subtitle="卡片「标为噪音 / 追踪后续」或 Agent 对话会沉淀在这里"
            actions={<Button size="sm" variant="danger" onClick={() => post('/preferences/reset-learned').then(r => { toast(`已重置 ${r.deleted} 条机器自动学习的偏好`); loadRules(); })}>重置隐式学习</Button>}>
            <div className="flex items-end gap-2 mb-3 flex-wrap border-b border-slate-100 pb-3">
              <select className={`${inputCls} w-28`} value={newPref.dimension} onChange={e => setNewPref({ ...newPref, dimension: e.target.value })}><option value="TAG">分类 TAG</option><option value="KEYWORD">关键词</option><option value="SOURCE">信源</option></select>
              <input className={`${inputCls} flex-1`} placeholder="目标（如 AI 或 关键词）" value={newPref.targetKey} onChange={e => setNewPref({ ...newPref, targetKey: e.target.value })} />
              <input type="number" step="0.1" className={`${inputCls} w-20`} value={newPref.weight} onChange={e => setNewPref({ ...newPref, weight: Number(e.target.value) })} />
              <Button size="sm" variant="outline" onClick={() => { if (newPref.targetKey.trim()) post('/preferences', newPref).then(() => { toast('偏好已添加'); setNewPref({ ...newPref, targetKey: '' }); loadRules(); }); }}>新增</Button>
            </div>
            <div className="max-h-[320px] overflow-y-auto divide-y divide-slate-50">
              {prefs.map(p => (
                <div key={p.id} className="flex items-center justify-between py-2 text-xs">
                  <div className="flex items-center gap-2"><Badge tone={p.isBlocked ? 'red' : 'slate'}>{p.dimension}</Badge><span className="font-medium text-slate-700">{p.targetKey}</span>{p.learned ? <span className="text-[10px] text-indigo-500">自动学习</span> : null}</div>
                  <div className="flex items-center gap-2"><span className={p.weight < 0 ? 'text-rose-600 font-medium' : 'text-emerald-600 font-medium'}>{p.weight > 0 ? `+${p.weight}` : p.weight}</span><button className="text-slate-400 hover:text-rose-500" onClick={() => del(`/preferences/${p.id}`).then(loadRules)}>删除</button></div>
                </div>
              ))}
            </div>
          </Card>
        </div>
      )}

      <Modal open={editorOpen} onClose={() => setEditorOpen(false)} title={editing.id ? `编辑推送任务 #${editing.id}` : '新建推送任务'} width="max-w-3xl"
        footer={<><Button variant="ghost" onClick={() => setEditorOpen(false)}>取消</Button><Button loading={saving} onClick={saveJob}>保存并应用调度</Button></>}>
        <div className="space-y-4">
          <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
            <Field label="任务名称" className="md:col-span-2"><input className={inputCls} value={editing.name || ''} onChange={e => setEditing({ ...editing, name: e.target.value })} placeholder="例如：每日 AI 早报" /></Field>
            <Field label="推送模式">
              <select className={inputCls} value={editing.mode || 'DIGEST'} onChange={e => setEditing({ ...editing, mode: e.target.value })}>
                <option value="DIGEST">定时简报 Digest</option><option value="BREAKING">突发快讯 Breaking</option>
              </select>
            </Field>
          </div>

          {editing.mode !== 'BREAKING' && (
            <div className="rounded-xl bg-slate-50 p-4 space-y-3">
              <div className="flex flex-wrap items-center gap-2">
                <span className="text-xs font-medium text-slate-600 mr-1">常用快捷：</span>
                {PRESETS.map(p => <button key={p.cron} type="button" onClick={() => setEditing({ ...editing, cronExpr: p.cron })} className={cn('px-2.5 py-1 rounded-md text-xs border transition-colors', editing.cronExpr === p.cron ? 'bg-indigo-600 text-white border-indigo-600' : 'bg-white text-slate-600 border-slate-200 hover:border-indigo-300')}>{p.label}</button>)}
              </div>
              <Field label="Cron 表达式（Spring 6 位：秒 分 时 日 月 周，兼容 5 位 Unix）">
                <input className={`${inputCls} font-mono`} value={editing.cronExpr || ''} onChange={e => setEditing({ ...editing, cronExpr: e.target.value })} />
              </Field>
              {cronInfo && (cronInfo.valid ? (
                <div className="text-xs text-emerald-700 bg-emerald-50 rounded-lg p-3 space-y-1">
                  <div className="font-medium">表达式有效 · 未来 5 次触发时间（Asia/Shanghai）：</div>
                  <div className="font-mono text-[11px]">{cronInfo.nextFive.join('  |  ')}</div>
                </div>
              ) : <div className="text-xs text-rose-600 bg-rose-50 rounded-lg p-2.5">表达式无效：{cronInfo.message}</div>)}
            </div>
          )}

          <div className="grid grid-cols-1 md:grid-cols-3 gap-4">
            <Field label="投递通道">
              <select className={inputCls} value={editing.channel || 'MOCK'} onChange={e => setEditing({ ...editing, channel: e.target.value })}>
                <option value="MOCK">MOCK 本地模拟（无需配置）</option><option value="FEISHU">FEISHU 飞书</option><option value="WEBHOOK">WEBHOOK 自定义群机器人</option>
              </select>
            </Field>
            <Field label="目标 ID（oc_群ID / ou_用户ID / Webhook URL）" className="md:col-span-2"><input className={`${inputCls} font-mono text-xs`} value={editing.targetId || ''} onChange={e => setEditing({ ...editing, targetId: e.target.value })} /></Field>
          </div>

          <div className="grid grid-cols-2 md:grid-cols-4 gap-4">
            <Field label="Top N 条数"><input type="number" min="1" max="30" className={inputCls} value={editing.topN || 6} onChange={e => setEditing({ ...editing, topN: Number(e.target.value) })} /></Field>
            <Field label={`最低价值分 ${editing.filter?.minScore ?? 5}`}><input type="range" min="1" max="10" step="0.5" className="w-full accent-indigo-600 mt-2" value={editing.filter?.minScore ?? 5} onChange={e => setEditing({ ...editing, filter: { ...editing.filter, minScore: Number(e.target.value) } })} /></Field>
            <Field label="回溯窗口（小时）"><input type="number" min="1" max="720" className={inputCls} value={editing.filter?.lookbackHours ?? 24} onChange={e => setEditing({ ...editing, filter: { ...editing.filter, lookbackHours: Number(e.target.value) } })} /></Field>
            <Field label="免打扰时段（DND）"><input className={`${inputCls} font-mono text-xs`} placeholder="23:00-07:30" value={editing.dndRange || ''} onChange={e => setEditing({ ...editing, dndRange: e.target.value })} /></Field>
          </div>

          <Field label="限定分类（不勾选表示不限）">
            <div className="flex flex-wrap gap-2">
              {CATEGORIES.map(c => {
                const active = (editing.filter?.categories || []).includes(c);
                return <button type="button" key={c} onClick={() => { const cur: string[] = editing.filter?.categories || []; const next = active ? cur.filter(x => x !== c) : [...cur, c]; setEditing({ ...editing, filter: { ...editing.filter, categories: next } }); }} className={cn('px-3 py-1 rounded-full text-xs border', active ? 'bg-indigo-600 text-white border-indigo-600' : 'bg-white text-slate-600 border-slate-200')}>{c}</button>;
              })}
            </div>
          </Field>
          <Field label="限定标题关键词（英文逗号分隔，留空不限）">
            <input className={inputCls} value={Array.isArray(editing.filter?.keywords) ? editing.filter.keywords.join(', ') : (editing.filter?.keywords || '')} onChange={e => setEditing({ ...editing, filter: { ...editing.filter, keywords: e.target.value } })} placeholder="如：OpenAI, 融资, 漏洞" />
          </Field>
        </div>
      </Modal>

      <Drawer open={previewOpen} onClose={() => setPreviewOpen(false)} title={`选品卡片模拟预览${preview ? ` · 共 ${preview.cardCount} 张卡片 / ${preview.selectedEvents?.length || 0} 个事件` : ''}`} width="max-w-2xl">
        {previewLoading ? <div className="py-20 text-center text-sm text-slate-400">正在按选品算法生成预览…</div> : preview && (
          <div className="space-y-4">
            <div className="flex items-center justify-between rounded-lg bg-indigo-50 px-3.5 py-2.5 text-xs text-indigo-800">
              <span>以下为真实选品与拆包渲染结果，当前不会发送到飞书。</span>
              <Button size="sm" loading={busyId === preview.jobId} onClick={() => triggerNow({ id: preview.jobId }, false)}>立即试推此任务</Button>
            </div>
            {preview.cards.length === 0 ? <Empty text="当前筛选条件下没有可选事件" /> : preview.cards.map((c: Row) => (
              <div key={c.index} className="rounded-2xl overflow-hidden border border-slate-200 shadow-sm bg-white">
                <div className={cn('px-4 py-3 flex items-center justify-between text-white', c.card?.header?.template === 'red' ? 'bg-rose-500' : 'bg-blue-600')}>
                  <span className="font-semibold text-sm">{c.card?.header?.title?.content}</span>
                  <span className="text-[10px] bg-white/20 px-2 py-0.5 rounded-full font-mono">{c.byteSize} B · {c.index}/{c.total}</span>
                </div>
                <div className="p-4 space-y-2">
                  {(c.card?.elements || []).map((el: Row, i: number) => {
                    if (el.tag === 'hr') return <hr key={i} className="border-slate-100 my-2" />;
                    if (el.tag === 'div') return <div key={i} className="text-sm"><MarkdownLite text={el.text?.content} className="text-xs" /></div>;
                    if (el.tag === 'action') return (
                      <div key={i} className="flex flex-wrap gap-2 pt-1 pb-2">
                        {(el.actions || []).map((b: Row, bi: number) => (
                          <button key={bi} type="button" onClick={() => {
                            const eid = Number(b.value?.event_id || c.eventIds[0]);
                            const act = b.value?.action;
                            if (act === 'noise' || act === 'track') {
                              post(`/events/${eid}/feedback`, { type: act }).then(() => toast(act === 'noise' ? '已标记噪音并降低同类偏好权重' : '已加入追踪并提高后续优先级')).catch(e => toast(e.message, 'error'));
                            } else {
                              onAskEvent(eid, act === 'compare' ? 'compare' : 'ask');
                            }
                          }}
                            className={cn('px-2.5 py-1 rounded-md text-xs border transition-colors cursor-pointer',
                              b.type === 'primary' ? 'bg-indigo-50 text-indigo-700 border-indigo-200 hover:bg-indigo-100' : b.type === 'danger' ? 'bg-rose-50 text-rose-600 border-rose-200' : 'bg-slate-50 text-slate-600 border-slate-200 hover:bg-slate-100')}
                            title={b.value?.action === 'noise' || b.value?.action === 'track' ? '立即执行反馈并更新偏好' : '自动锚定此事件并跳转到 Agent 调试面板执行追问'}>
                            {b.text?.content}
                          </button>
                        ))}
                      </div>
                    );
                    return null;
                  })}
                </div>
              </div>
            ))}
          </div>
        )}
      </Drawer>
    </div>
  );
}
