import { useEffect, useState } from 'react';
import { Download, GitMerge, Layers, MessageSquareText, RefreshCw, Search, Scissors, Send, VolumeX } from 'lucide-react';
import { api, downloadAuth, patch, post } from '../api';
import type { Row } from '../types';
import { Badge, Button, Card, Drawer, Empty, Field, InlineMd, Modal, cn, inputCls, scoreTone, statusTone, useToast, fmtTime } from '../components/ui';

const CATS = ['全部', 'AI', '后端', '硬件', '财经', '安全', '其他'];

export default function Events({ initialOpenId, onAskEvent }: { initialOpenId?: number | null; onAskEvent: (eventId: number) => void }) {
  const [items, setItems] = useState<Row[]>([]);
  const [total, setTotal] = useState(0);
  const [q, setQ] = useState('');
  const [category, setCategory] = useState('全部');
  const [status, setStatus] = useState('ALL');
  const [sort, setSort] = useState('score');
  const [loading, setLoading] = useState(true);
  const [selected, setSelected] = useState<number[]>([]);
  const [mergeMode, setMergeMode] = useState(false);
  const [mergeTargetId, setMergeTargetId] = useState<number | null>(null);
  const [detail, setDetail] = useState<Row | null>(null);
  const [splitMode, setSplitMode] = useState(false);
  const [splitIds, setSplitIds] = useState<number[]>([]);
  const [scoreInput, setScoreInput] = useState(5);
  const [pushOpen, setPushOpen] = useState(false);
  const [pushJobs, setPushJobs] = useState<Row[]>([]);
  const [pushTargetJob, setPushTargetJob] = useState<number | ''>('');
  const toast = useToast();

  const load = async () => {
    setLoading(true);
    try {
      const params = new URLSearchParams({ limit: '100', sort });
      if (q) params.set('q', q);
      if (category !== '全部') params.set('category', category);
      if (status !== 'ALL') params.set('status', status);
      const r = await api(`/events?${params.toString()}`);
      setItems(r.items || []); setTotal(r.total || 0);
    } catch (e: any) { toast(e.message, 'error'); } finally { setLoading(false); }
  };

  useEffect(() => { load(); }, [category, status, sort]);

  const openDetail = async (id: number) => {
    try { const d = await api(`/events/${id}`); setDetail(d); setScoreInput(d.importanceScore); setSplitMode(false); setSplitIds([]); }
    catch (e: any) { toast(e.message, 'error'); }
  };

  useEffect(() => { if (initialOpenId) openDetail(initialOpenId); }, [initialOpenId]);

  const doMerge = async (targetId?: number) => {
    if (selected.length < 2) return toast('请至少勾选 2 个事件进行合并', 'info');
    const target = targetId || selected[0];
    const sources = selected.filter(id => id !== target);
    try {
      await post('/events/merge', { targetEventId: target, sourceEventIds: sources });
      toast(`已将 ${sources.length} 个事件合并到 #${target}`);
      setSelected([]); setMergeMode(false); load();
      if (detail && sources.includes(detail.id)) setDetail(null);
    } catch (e: any) { toast(e.message, 'error'); }
  };

  const doSplit = async () => {
    if (!detail || splitIds.length === 0) return toast('请先勾选要拆分出的文章', 'info');
    try {
      const r = await post(`/events/${detail.id}/split`, { articleIds: splitIds });
      toast(`已拆分出新事件 #${r.id}`);
      setSplitMode(false); setSplitIds([]); load(); openDetail(detail.id);
    } catch (e: any) { toast(e.message, 'error'); }
  };

  const exportMd = async (evId: number) => {
    try {
      const r = await post(`/events/${evId}/export-md`);
      const blob = new Blob([r.markdown], { type: 'text/markdown;charset=utf-8' });
      const url = URL.createObjectURL(blob);
      const a = document.createElement('a'); a.href = url; a.download = r.filename; a.click();
      URL.revokeObjectURL(url);
      toast('Markdown 笔记已导出');
    } catch (e: any) { toast(e.message, 'error'); }
  };

  const summary = detail?.summary || {};

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-xl font-bold text-slate-900">事件库与时间线审阅</h2>
          <p className="text-sm text-slate-500 mt-0.5">跨源聚类事件、结构化摘要、多信源分歧与人工合并/拆分纠偏</p>
        </div>
        <div className="flex items-center gap-2">
          <Button size="sm" variant={mergeMode ? 'default' : 'outline'} onClick={() => { setMergeMode(!mergeMode); setSelected([]); }}><GitMerge className="h-3.5 w-3.5" />{mergeMode ? '退出合并模式' : '勾选合并事件'}</Button>
          {mergeMode && selected.length >= 2 && (
            <div className="flex items-center gap-2 bg-white border border-slate-200 rounded-lg px-2 py-1">
              <span className="text-xs text-slate-500">合并到：</span>
              <select className="text-xs rounded border border-slate-200 px-1.5 py-1 max-w-[220px]" value={mergeTargetId || selected[0]} onChange={e => setMergeTargetId(Number(e.target.value))}>
                {selected.map(id => { const ev = items.find(x => x.id === id); return <option key={id} value={id}>#{id} {ev?.topicTitle?.slice(0, 20)}</option>; })}
              </select>
            </div>
          )}
          {mergeMode && <Button size="sm" disabled={selected.length < 2} onClick={() => doMerge(mergeTargetId || selected[0])}>合并所选 ({selected.length})</Button>}
          {mergeMode && selected.length > 0 && (
            <>
              <Button size="sm" variant="outline" onClick={async () => {
                try {
                  const r = await post('/events/batch-status', { eventIds: selected, status: 'ARCHIVED' });
                  toast(`已归档 ${r.updated} 条事件`);
                  setSelected([]); setMergeMode(false); load();
                } catch (e: any) { toast(e.message, 'error'); }
              }}>批量归档</Button>
              <Button size="sm" variant="outline" onClick={async () => {
                try {
                  const r = await post('/events/batch-status', { eventIds: selected, status: 'NOISE' });
                  toast(`已标记 ${r.updated} 条为噪音`);
                  setSelected([]); setMergeMode(false); load();
                } catch (e: any) { toast(e.message, 'error'); }
              }}>标为噪音</Button>
            </>
          )}
          <Button
            size="sm"
            variant="outline"
            onClick={async () => {
              const params = new URLSearchParams({ limit: '50' });
              if (q) params.set('q', q);
              if (category !== '全部') params.set('category', category);
              if (status !== 'ALL') params.set('status', status);
              try {
                await downloadAuth(`/events/export-digest?${params.toString()}`, `pulseweaver-digest-${new Date().toISOString().slice(0, 10)}.md`);
                toast('情报简报已导出');
              } catch (e: any) { toast(e.message, 'error'); }
            }}
          ><Download className="h-3.5 w-3.5" />导出简报</Button>
          <Button size="sm" variant="outline" onClick={load}><RefreshCw className="h-3.5 w-3.5" />刷新</Button>
        </div>
      </div>

      <Card>
        <div className="flex flex-wrap items-center gap-3 mb-5">
          <div className="relative flex-1 min-w-[200px] max-w-sm">
            <Search className="absolute left-3 top-2.5 h-4 w-4 text-slate-400" />
            <input className={`${inputCls} pl-9`} placeholder="搜索事件标题或摘要关键词，回车检索" value={q} onChange={e => setQ(e.target.value)} onKeyDown={e => e.key === 'Enter' && load()} />
          </div>
          <div className="flex flex-wrap gap-1.5">
            {CATS.map(c => <button key={c} onClick={() => setCategory(c)} className={cn('px-2.5 py-1.5 rounded-lg text-xs font-medium transition-colors', category === c ? 'bg-indigo-600 text-white' : 'bg-slate-100 text-slate-600 hover:bg-slate-200')}>{c}</button>)}
          </div>
          <select className={`${inputCls} w-36`} value={status} onChange={e => setStatus(e.target.value)}>
            <option value="ALL">全部状态</option><option value="SUMMARIZED">已摘要</option><option value="NOISE">噪音</option><option value="SCORED">待摘要</option>
          </select>
          <select className={`${inputCls} w-32`} value={sort} onChange={e => setSort(e.target.value)}><option value="score">按价值分</option><option value="time">按更新时间</option></select>
        </div>

        {loading ? <div className="py-16 text-center text-sm text-slate-400">加载事件库…</div> : items.length === 0 ? <Empty text="暂无匹配事件，可在信源管理中立即抓取 RSS" /> : (
          <div className="grid grid-cols-1 lg:grid-cols-2 gap-4">
            {items.map(ev => (
              <div key={ev.id} onClick={() => {
                if (mergeMode) {
                  setSelected(prev => {
                    const next = prev.includes(ev.id) ? prev.filter(x => x !== ev.id) : [...prev, ev.id];
                    if (!next.includes(mergeTargetId || 0)) setMergeTargetId(next[0] || null);
                    return next;
                  });
                } else openDetail(ev.id);
              }}
                className={cn('rounded-xl border p-4 cursor-pointer transition-all hover:shadow-md space-y-2.5',
                  selected.includes(ev.id) ? 'border-indigo-500 bg-indigo-50/30 ring-2 ring-indigo-100' : 'border-slate-200 bg-white')}>
                <div className="flex items-center gap-2 flex-wrap">
                  <span className={cn('rounded-md px-2 py-0.5 text-xs font-bold', scoreTone(Number(ev.importanceScore)))}>{Number(ev.importanceScore).toFixed(1)} 分</span>
                  <Badge tone="indigo">{ev.category || '其他'}</Badge>
                  <Badge tone={statusTone(ev.status)}>{ev.status}</Badge>
                  <span className="text-[11px] text-slate-400 ml-auto">{ev.articleCount} 篇报道 · {fmtTime(ev.updatedAt)}</span>
                </div>
                <h3 className="font-semibold text-sm text-slate-900 leading-snug line-clamp-2 flex gap-2">
                  {mergeMode && <input type="checkbox" readOnly checked={selected.includes(ev.id)} className="mt-1 accent-indigo-600" />}
                  <span>{ev.topicTitle}</span>
                </h3>
                <p className="text-xs text-slate-600 line-clamp-2 leading-relaxed">{ev.summary?.headline || '摘要生成中…'}</p>
              </div>
            ))}
          </div>
        )}
        {total > items.length && <div className="text-center text-xs text-slate-400 mt-4">显示 {items.length} / 共 {total} 个事件</div>}
      </Card>

      <Drawer open={!!detail} onClose={() => setDetail(null)} title={detail ? `#${detail.id} · ${detail.topicTitle}` : ''} width="max-w-3xl">
        {detail && (
          <div className="space-y-6">
            <div className="flex flex-wrap items-center gap-2">
              <span className={cn('rounded-md px-2.5 py-1 text-xs font-bold', scoreTone(Number(detail.importanceScore)))}>{Number(detail.importanceScore).toFixed(1)} 分</span>
              <Badge tone="indigo">{detail.category}</Badge>
              <Badge tone={statusTone(detail.status)}>{detail.status}</Badge>
              <div className="ml-auto flex flex-wrap items-center gap-2">
                <Button size="sm" variant="outline" onClick={() => onAskEvent(detail.id)}><MessageSquareText className="h-3.5 w-3.5" />追问 Agent</Button>
                <Button size="sm" variant="outline" onClick={() => { api('/push-jobs').then(js => { setPushJobs(js); setPushOpen(true); }); }}><Send className="h-3.5 w-3.5" />立即补推</Button>
                <Button size="sm" variant="outline" onClick={() => exportMd(detail.id)}><Download className="h-3.5 w-3.5" />导出 Markdown</Button>
              </div>
            </div>

            <Card className="bg-slate-50/60" title="结构化摘要（主力模型 / 本地结构化提炼）">
              <div className="space-y-4">
                <p className="font-medium text-slate-900 text-sm leading-relaxed">{summary.headline}</p>
                <div className="space-y-2">
                  {(summary.key_points || []).map((kp: any, i: number) => {
                    const point = typeof kp === 'string' ? kp : kp.point;
                    const cited: number[] = typeof kp === 'string' ? [] : (kp.cited_article_ids || []);
                    return (
                      <div key={i} className="text-xs text-slate-700 leading-relaxed flex gap-2">
                        <span className="text-indigo-500 font-bold shrink-0">{i + 1}.</span>
                        <div><InlineMd text={point} /><div className="flex flex-wrap gap-1.5 mt-1">{cited.map(cid => {
                          const a = (detail.articles || []).find((x: Row) => Number(x.id) === Number(cid));
                          return a ? <a key={cid} href={a.url} target="_blank" rel="noreferrer" className="text-[11px] text-indigo-600 hover:underline">[{cid}] {String(a.title).slice(0, 24)}…</a> : <span key={cid} className="text-[11px] text-slate-400">[{cid}]</span>;
                        })}</div></div>
                      </div>
                    );
                  })}
                </div>
                {(summary.perspectives || []).length > 0 && <div className="border-t border-slate-200/70 pt-3 space-y-1"><div className="text-xs font-semibold text-slate-700">多信源视角 / 分歧</div>{summary.perspectives.map((p: string, i: number) => <p key={i} className="text-xs text-slate-600">• {p}</p>)}</div>}
              </div>
            </Card>

            <div className="flex flex-wrap items-end gap-3 rounded-xl border border-slate-200 p-4">
              <Field label="人工调整价值分" className="w-32"><input type="number" step="0.1" min="1" max="10" className={inputCls} value={scoreInput} onChange={e => setScoreInput(Number(e.target.value))} /></Field>
              <Button size="sm" onClick={() => patch(`/events/${detail.id}`, { importanceScore: scoreInput }).then(d => { setDetail(d); setScoreInput(d.importanceScore); toast('价值分已更新'); load(); })}>保存分数</Button>
              <Button size="sm" variant="danger" onClick={() => patch(`/events/${detail.id}`, { status: detail.status === 'NOISE' ? 'SUMMARIZED' : 'NOISE' }).then(d => { setDetail(d); toast(d.status === 'NOISE' ? '已标为噪音' : '已恢复为有效事件'); load(); })}><VolumeX className="h-3.5 w-3.5" />{detail.status === 'NOISE' ? '取消噪音' : '标为噪音'}</Button>
              <Button size="sm" variant="outline" onClick={() => { setSplitMode(!splitMode); setSplitIds([]); }}><Scissors className="h-3.5 w-3.5" />{splitMode ? '取消拆分' : '拆分事件'}</Button>
              {splitMode && <Button size="sm" onClick={doSplit}>确认拆分 ({splitIds.length} 篇)</Button>}
            </div>

            {splitMode && <div className="text-xs text-amber-700 bg-amber-50 rounded-lg px-3 py-2">勾选被错误合并进来的原文文章，点击「确认拆分」将其拆成独立事件：</div>}

            <div className="grid grid-cols-1 lg:grid-cols-2 gap-5">
              <div>
                <h4 className="text-sm font-semibold text-slate-800 mb-3 flex items-center gap-2"><Layers className="h-4 w-4 text-indigo-500" />时间线演变（{detail.timeline?.length || 0} 个节点）</h4>
                <div className="relative pl-5 space-y-4 border-l-2 border-indigo-100">
                  {(detail.timeline || []).map((t: Row) => (
                    <div key={t.id} className="relative">
                      <span className="absolute -left-[25px] top-1 w-2.5 h-2.5 rounded-full bg-indigo-500 ring-4 ring-white" />
                      <div className="text-[11px] text-slate-400">{t.happenedAtIso || fmtTime(t.happenedAt)}</div>
                      <p className="text-xs text-slate-700 mt-0.5 leading-relaxed">{t.deltaSummary}</p>
                      <div className="text-[11px] text-indigo-500 mt-0.5">关联信源 {(t.citedIds || []).map((id: number) => `#${id}`).join(', ')}</div>
                    </div>
                  ))}
                </div>
              </div>

              <div>
                <h4 className="text-sm font-semibold text-slate-800 mb-3">关联原文列表（{detail.articles?.length || 0}）</h4>
                <div className="space-y-2.5">
                  {(detail.articles || []).map((a: Row) => (
                    <label key={a.id} className={cn('block rounded-lg border p-3 text-xs', splitIds.includes(a.id) ? 'border-indigo-400 bg-indigo-50/40' : 'border-slate-200')}>
                      <div className="flex items-start gap-2">
                        {splitMode && <input type="checkbox" className="mt-0.5 accent-indigo-600" checked={splitIds.includes(a.id)} onChange={() => setSplitIds(prev => prev.includes(a.id) ? prev.filter(x => x !== a.id) : [...prev, a.id])} />}
                        <div className="min-w-0 flex-1">
                          <div className="text-slate-400 text-[11px] mb-1">ID {a.id} · {a.sourceName || '信源'} · {fmtTime(a.publishedAt)}</div>
                          <a href={a.url} target="_blank" rel="noreferrer" className="text-indigo-600 hover:underline font-medium leading-snug">{a.title}</a>
                        </div>
                      </div>
                    </label>
                  ))}
                </div>
              </div>
            </div>
          </div>
        )}
      </Drawer>

      <Modal open={pushOpen} onClose={() => setPushOpen(false)} title="立即补推事件到推送通道"
        footer={<><Button variant="ghost" onClick={() => setPushOpen(false)}>取消</Button><Button onClick={() => {
          post(`/events/${detail?.id}/push-now`, { jobId: pushTargetJob || undefined }).then(r => { toast(`补推完成：成功 ${r.sentEvents} 个，失败 ${r.failedEvents} 个`); setPushOpen(false); }).catch(e => toast(e.message, 'error'));
        }}>确认补推</Button></>}>
        <Field label="选择投递任务（使用其通道与目标，不重复占用简报配额）">
          <select className={inputCls} value={pushTargetJob} onChange={e => setPushTargetJob(e.target.value ? Number(e.target.value) : '')}>
            <option value="">默认第一个任务</option>
            {pushJobs.map(j => <option key={j.id} value={j.id}>{j.name} ({j.channel})</option>)}
          </select>
        </Field>
      </Modal>
    </div>
  );
}
