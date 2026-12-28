import { useEffect, useState } from 'react';
import { CheckCircle2, ChevronDown, ChevronRight, Cpu, FlaskConical, GitBranch, MessageSquare, Play, Send, Sparkles } from 'lucide-react';
import { api, post } from '../api';
import type { Row } from '../types';
import { Badge, Button, Card, Empty, Field, JsonBlock, MarkdownLite, cn, inputCls, useToast, fmtTime } from '../components/ui';

export default function Traces({ initialPinnedEventId, initialTraceId, seed, onSeedConsumed }: {
  initialPinnedEventId?: number | null;
  initialTraceId?: string | null;
  seed?: { eventId: number; prompt?: string; nonce: number } | null;
  onSeedConsumed?: () => void;
}) {
  const [tab, setTab] = useState<'debug' | 'waterfall' | 'stats'>('debug');
  const [traces, setTraces] = useState<Row[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(initialTraceId || null);
  const [detail, setDetail] = useState<Row | null>(null);
  const [modelStats, setModelStats] = useState<Row | null>(null);
  const [evalHistory, setEvalHistory] = useState<Row[]>([]);
  const [evalRun, setEvalRun] = useState<Row | null>(null);
  const [evalRunning, setEvalRunning] = useState(false);
  const [expanded, setExpanded] = useState<Record<number, boolean>>({});

  const [messages, setMessages] = useState<Array<{ role: 'user' | 'assistant'; text: string; data?: Row }>>([
    { role: 'assistant', text: '我是 PulseWeaver 情报助手。可以直接提问检索归档库，或点击「锚定卡片追问」体验飞书引用回复上下文固定。没有配置模型 API Key 时，会自动使用本地确定性工具规划器完成检索与引用回答。' }
  ]);
  const [input, setInput] = useState('');
  const [pinnedEventId, setPinnedEventId] = useState<string>(initialPinnedEventId ? String(initialPinnedEventId) : '');
  const [parentMsgId, setParentMsgId] = useState('');
  const [sending, setSending] = useState(false);
  const [recentEvents, setRecentEvents] = useState<Row[]>([]);
  const toast = useToast();

  const loadTraces = () => api('/traces?limit=120').then(setTraces).catch(e => toast(e.message, 'error'));
  const loadStats = () => { api('/traces/model-stats').then(setModelStats).catch(() => {}); api('/traces/evals').then(setEvalHistory).catch(() => {}); };
  const loadTraceDetail = (id: string) => api(`/traces/${encodeURIComponent(id)}`).then(d => { setDetail(d); setTab('waterfall'); }).catch(e => toast(e.message, 'error'));

  useEffect(() => { loadTraces(); loadStats(); api('/events?limit=12').then(r => setRecentEvents(r.items || [])).catch(() => {}); }, []);
  useEffect(() => { if (initialPinnedEventId) setPinnedEventId(String(initialPinnedEventId)); }, [initialPinnedEventId]);
  useEffect(() => { if (initialTraceId) loadTraceDetail(initialTraceId); }, [initialTraceId]);
  useEffect(() => {
    if (seed) {
      setTab('debug');
      setParentMsgId('');
      setPinnedEventId(String(seed.eventId));
      if (seed.prompt) sendChat(seed.prompt, String(seed.eventId));
      onSeedConsumed?.();
    }
  }, [seed?.nonce]);

  const sendChat = async (preset?: string, overridePinnedId?: string) => {
    const text = (preset || input).trim();
    if (!text || sending) return;
    if (!preset) setInput('');
    setMessages(prev => [...prev, { role: 'user', text }]);
    setSending(true);
    try {
      const body: Row = { message: text, sessionId: 'web_debug_session' };
      const pinnedVal = overridePinnedId !== undefined ? overridePinnedId : pinnedEventId;
      if (pinnedVal.trim()) body.pinnedEventId = Number(pinnedVal.trim());
      if (overridePinnedId === undefined && parentMsgId.trim()) body.parentMsgId = parentMsgId.trim();
      const r = await post('/agent/chat', body);
      setMessages(prev => [...prev, { role: 'assistant', text: r.answer, data: r }]);
      loadTraces();
    } catch (e: any) {
      toast(e.message, 'error');
      setMessages(prev => [...prev, { role: 'assistant', text: `调用失败：${e.message}` }]);
    } finally { setSending(false); }
  };

  const runEval = async () => {
    setEvalRunning(true);
    try {
      const r = await post('/traces/evals/run');
      setEvalRun(r);
      toast(`25 条评测集完成：通过 ${r.passedCases}/${r.totalCases}`);
      loadStats();
    } catch (e: any) { toast(e.message, 'error'); } finally { setEvalRunning(false); }
  };

  const maxStepLat = Math.max(10, ...(detail?.steps || []).map((s: Row) => Number(s.latencyMs) || 0));

  return (
    <div className="space-y-5">
      <div>
        <h2 className="text-xl font-bold text-slate-900">Agent 对话轨迹与评测面板</h2>
        <p className="text-sm text-slate-500 mt-0.5">上下文锚定调试、Tool 调用瀑布流、模型降级率与 25 条离线评测集</p>
      </div>

      <div className="flex items-center gap-1 border-b border-slate-200 overflow-x-auto">
        {([['debug', 'Agent 调试对话', MessageSquare], ['waterfall', 'Trace 瀑布流', GitBranch], ['stats', '成本统计与评测集', FlaskConical]] as any).map(([k, label, Icon]: any) => (
          <button key={k} onClick={() => setTab(k)} className={cn('flex items-center gap-2 px-4 py-2.5 text-sm font-medium border-b-2 transition-colors -mb-px whitespace-nowrap', tab === k ? 'border-indigo-600 text-indigo-600' : 'border-transparent text-slate-500 hover:text-slate-800')}>
            <Icon className="h-4 w-4" />{label}
          </button>
        ))}
      </div>

      {tab === 'debug' && (
        <div className="grid grid-cols-1 lg:grid-cols-4 gap-5">
          <Card className="lg:col-span-3" title="对话调试台（同步执行 Agent + 落库 Trace）">
            <div className="space-y-4">
              <div className="max-h-[540px] min-h-[340px] overflow-y-auto space-y-4 pr-1">
                {messages.map((m, i) => (
                  <div key={i} className={cn('flex', m.role === 'user' ? 'justify-end' : 'justify-start')}>
                    <div className={cn('max-w-[88%] rounded-2xl px-4 py-3', m.role === 'user' ? 'bg-indigo-600 text-white text-sm' : 'bg-slate-50 border border-slate-200')}>
                      {m.role === 'user' ? <p className="leading-relaxed">{m.text}</p> : <MarkdownLite text={m.text} />}
                      {m.data?.citedArticles?.length > 0 && (
                        <div className="mt-3 pt-2.5 border-t border-slate-200 flex flex-wrap gap-1.5">
                          {(m.data?.citedArticles || []).map((c: Row) => (
                            <a key={c.ref} href={c.url} target="_blank" rel="noreferrer" className="text-[11px] bg-white border border-slate-200 rounded-md px-2 py-1 text-indigo-600 hover:bg-indigo-50 max-w-[260px] truncate">[{c.ref}] {c.title}</a>
                          ))}
                        </div>
                      )}
                      {m.data?.confirmationCard && (
                        <div className="mt-3 rounded-xl border border-amber-200 bg-amber-50 p-3 space-y-2.5">
                          <div className="text-xs font-semibold text-amber-900">{m.data.confirmationCard.title}</div>
                          <p className="text-xs text-amber-800">{m.data.confirmationCard.summary}</p>
                          <div className="flex gap-2">
                            <Button size="sm" onClick={() => post('/agent/confirm', { token: m.data!.confirmationCard.confirmationToken, approved: true }).then(r => { toast(r.message); setMessages(prev => [...prev, { role: 'assistant', text: `确认结果：${r.message}` }]); }).catch(e => toast(e.message, 'error'))}>确认执行</Button>
                            <Button size="sm" variant="outline" onClick={() => post('/agent/confirm', { token: m.data!.confirmationCard.confirmationToken, approved: false }).then(r => toast(r.message))}>取消</Button>
                          </div>
                        </div>
                      )}
                      {m.data && (
                        <div className="mt-2 flex flex-wrap items-center gap-2 text-[11px] text-slate-400">
                          <span>模型：{m.data.modelUsed}{m.data.isFallback ? '（降级）' : ''} · 耗时 {m.data.latencyMs}ms</span>
                          <button onClick={() => loadTraceDetail(m.data!.traceId)} className="text-indigo-600 hover:underline">查看瀑布 Trace →</button>
                        </div>
                      )}
                    </div>
                  </div>
                ))}
                {sending && <div className="text-xs text-indigo-600 bg-indigo-50 inline-block px-3 py-2 rounded-lg">Agent 正在调用工具并推理…</div>}
              </div>

              <div className="flex flex-wrap gap-1.5">
                {['有哪些 AI 大模型最新动态？', 'Linux 安全漏洞相关报道有哪些？', '把晚报改到 22 点', '对比当前事件各信源观点与分歧'].map(q => (
                  <button key={q} onClick={() => sendChat(q)} className="text-[11px] rounded-full bg-slate-100 hover:bg-indigo-50 hover:text-indigo-700 px-2.5 py-1 text-slate-600 transition-colors">{q}</button>
                ))}
              </div>

              <div className="flex gap-2">
                <textarea className={`${inputCls} resize-none`} rows={2} placeholder="输入测试问题（支持引用上下文锚定后追问）…" value={input} onChange={e => setInput(e.target.value)} onKeyDown={e => { if (e.key === 'Enter' && !e.shiftKey) { e.preventDefault(); sendChat(); } }} />
                <Button className="self-end" loading={sending} onClick={() => sendChat()}><Send className="h-4 w-4" />发送</Button>
              </div>
            </div>
          </Card>

          <Card title="上下文锚定 (Context Pinning)" subtitle="模拟飞书回复卡片或按钮追问">
            <div className="space-y-4">
              <Field label="按平台消息 ID 锚定（查 push_bindings）">
                <input className={`${inputCls} font-mono text-xs`} placeholder="om_demo_card_001" value={parentMsgId} onChange={e => setParentMsgId(e.target.value)} />
              </Field>
              <Button size="sm" variant="outline" className="w-full" onClick={() => { setParentMsgId('om_demo_card_001'); toast('已填入演示推送卡片消息 ID'); }}>使用演示推送卡片</Button>
              <Field label="或直接指定事件 ID">
                <input type="number" className={inputCls} placeholder="事件 ID" value={pinnedEventId} onChange={e => setPinnedEventId(e.target.value)} />
              </Field>
              {recentEvents.length > 0 && (
                <div className="space-y-1.5">
                  <div className="text-[11px] text-slate-400">最近活跃事件快速选择</div>
                  {recentEvents.slice(0, 5).map(ev => (
                    <button key={ev.id} onClick={() => { setPinnedEventId(String(ev.id)); setParentMsgId(''); }} className={cn('w-full text-left rounded-lg px-2.5 py-2 text-xs border transition-colors', pinnedEventId === String(ev.id) ? 'border-indigo-400 bg-indigo-50 text-indigo-700' : 'border-slate-200 text-slate-600 hover:bg-slate-50')}>
                      <span className="font-mono mr-1.5 text-slate-400">#{ev.id}</span>{ev.topicTitle?.slice(0, 22)}…
                    </button>
                  ))}
                </div>
              )}
              <Button size="sm" variant="ghost" className="w-full" onClick={() => { setPinnedEventId(''); setParentMsgId(''); }}>清空锚定</Button>
            </div>
          </Card>
        </div>
      )}

      {tab === 'waterfall' && (
        <div className="grid grid-cols-1 lg:grid-cols-12 gap-5">
          <Card className="lg:col-span-4" title="对话记录" actions={<Button size="sm" variant="ghost" onClick={loadTraces}>刷新</Button>}>
            <div className="space-y-2 max-h-[640px] overflow-y-auto pr-1">
              {traces.map(t => (
                <button key={t.traceId} onClick={() => loadTraceDetail(t.traceId)} className={cn('w-full text-left rounded-xl border p-3 transition-colors', selectedId === t.traceId ? 'border-indigo-400 bg-indigo-50/60' : 'border-slate-100 hover:bg-slate-50')}>
                  <div className="text-xs font-medium text-slate-800 line-clamp-2">{t.userQuery}</div>
                  <div className="flex items-center justify-between mt-2 text-[10px] text-slate-400"><span>{t.modelUsed} · {t.latencyMs}ms</span><span>{fmtTime(t.createdAt)}</span></div>
                </button>
              ))}
            </div>
          </Card>

          <Card className="lg:col-span-8" title={detail ? '执行链路瀑布' : '选择左侧任意 Trace 查看详情'} subtitle={detail ? `Trace ID: ${detail.traceId} · 模型 ${detail.modelUsed}` : undefined}>
            {!detail ? <Empty text="点击左侧记录查看上下文锚定、Tool 入参/返回、模型调用与引用校验链路" /> : (
              <div className="space-y-4">
                <div className="rounded-xl bg-slate-900 text-white p-4 text-sm space-y-2">
                  <div className="text-xs text-slate-400">用户输入</div>
                  <div>{detail.userQuery}</div>
                  <div className="flex flex-wrap gap-3 text-xs text-slate-300 pt-1 border-t border-slate-800">
                    <span>Token In: {detail.tokensIn}</span><span>Token Out: {detail.tokensOut}</span><span>总耗时: {detail.latencyMs}ms</span><span>降级: {detail.isFallback ? '是' : '否'}</span>
                  </div>
                </div>

                <div className="space-y-2.5">
                  {(detail.steps || []).map((s: Row, i: number) => (
                    <div key={i} className="rounded-xl border border-slate-200 overflow-hidden">
                      <button onClick={() => setExpanded(prev => ({ ...prev, [i]: !prev[i] }))} className="w-full flex items-center gap-3 px-4 py-3 hover:bg-slate-50 text-left">
                        {expanded[i] ? <ChevronDown className="h-4 w-4 text-slate-400 shrink-0" /> : <ChevronRight className="h-4 w-4 text-slate-400 shrink-0" />}
                        <Badge tone={s.type === 'tool_call' ? 'indigo' : s.type === 'model_call' ? 'purple' : s.type === 'citation_validation' ? 'green' : 'slate'}>{s.type}</Badge>
                        <span className="text-xs font-medium text-slate-800 flex-1 truncate">{s.name}</span>
                        <div className="hidden md:block w-32 h-1.5 rounded-full bg-slate-100 overflow-hidden"><div className="h-full bg-indigo-400 rounded-full" style={{ width: `${Math.max(4, (Number(s.latencyMs) / maxStepLat) * 100)}%` }} /></div>
                        <span className="text-xs font-mono text-slate-500 w-16 text-right">{s.latencyMs}ms</span>
                      </button>
                      {expanded[i] && (
                        <div className="px-4 pb-3 border-t border-slate-100 pt-2 grid grid-cols-1 md:grid-cols-2 gap-3">
                          <div><div className="text-[11px] font-medium text-slate-500">输入参数</div><JsonBlock data={s.input} /></div>
                          <div><div className="text-[11px] font-medium text-slate-500">返回结果 / 指标</div><JsonBlock data={s.output} /></div>
                        </div>
                      )}
                    </div>
                  ))}
                </div>

                <div className="rounded-xl border border-emerald-200 bg-emerald-50/40 p-4">
                  <div className="text-xs font-semibold text-emerald-800 mb-2 flex items-center gap-1.5"><CheckCircle2 className="h-3.5 w-3.5" />最终回复</div>
                  <MarkdownLite text={detail.finalAnswer} />
                </div>
              </div>
            )}
          </Card>
        </div>
      )}

      {tab === 'stats' && (
        <div className="space-y-5">
          {modelStats?.todayUsage && (
            <div className="grid grid-cols-2 lg:grid-cols-4 gap-4">
              <div className="bg-white rounded-xl border border-slate-200 p-4"><div className="text-xs text-slate-500">今日 Token</div><div className="text-xl font-bold text-slate-900 mt-1">{(Number(modelStats.todayUsage.tokensIn || 0) + Number(modelStats.todayUsage.tokensOut || 0)).toLocaleString()}</div></div>
              <div className="bg-white rounded-xl border border-slate-200 p-4"><div className="text-xs text-slate-500">今日预估费用 / 预算占用</div><div className="text-xl font-bold text-slate-900 mt-1">¥{modelStats.todayUsage.estimatedCost} <span className="text-xs text-slate-500">/ {modelStats.todayUsage.budgetUsagePercent}%</span></div></div>
              <div className="bg-white rounded-xl border border-slate-200 p-4"><div className="text-xs text-slate-500">本月累计 Token</div><div className="text-xl font-bold text-slate-900 mt-1">{Number(modelStats.todayUsage.monthlyTokens || 0).toLocaleString()}</div></div>
              <div className="bg-white rounded-xl border border-slate-200 p-4"><div className="text-xs text-slate-500">月预算占用 / 预估费用</div><div className="text-xl font-bold text-slate-900 mt-1">{modelStats.todayUsage.monthlyBudgetUsagePercent}% <span className="text-xs text-slate-500">/ ¥{modelStats.todayUsage.monthlyEstimatedCost || 0}</span></div></div>
            </div>
          )}
          <div className="grid grid-cols-1 lg:grid-cols-2 gap-5">
            <Card title="按模型维度调用统计" subtitle="含触发 Fallback 降级次数与比例">
              {modelStats?.byModel?.length ? (
                <table className="w-full text-xs text-left">
                  <thead><tr className="text-slate-400 border-b border-slate-100"><th className="py-2 font-medium">模型</th><th className="py-2 font-medium">次数</th><th className="py-2 font-medium">平均耗时</th><th className="py-2 font-medium">降级率</th><th className="py-2 font-medium">Tokens</th></tr></thead>
                  <tbody className="divide-y divide-slate-50">
                    {modelStats.byModel.map((m: Row) => (
                      <tr key={m.model}><td className="py-2.5 font-mono font-medium text-slate-700">{m.model}</td><td className="py-2.5">{m.calls}</td><td className="py-2.5">{m.avgLatencyMs}ms</td><td className="py-2.5">{m.fallbackRate}%</td><td className="py-2.5">{Number(m.tokensIn) + Number(m.tokensOut)}</td></tr>
                    ))}
                  </tbody>
                </table>
              ) : <Empty text="暂无模型调用统计" />}
            </Card>

            <Card title="25 条离线评测集" subtitle="覆盖 URL/SimHash 去重准确率、Tool 选择命中率与引用忠实度"
              actions={<Button size="sm" loading={evalRunning} onClick={runEval}><Play className="h-3.5 w-3.5" />立即跑评测</Button>}>
              {(() => {
                const latest = evalRun || (evalHistory.length ? evalHistory[evalHistory.length - 1] : null);
                if (!latest) return <Empty text="尚未运行评测，点击右上角按钮运行 25 条基准用例" />;
                return (
                  <div className="space-y-4">
                    <div className="grid grid-cols-3 gap-3">
                      <div className="rounded-xl bg-blue-50 p-3 text-center"><div className="text-xs text-blue-600">去重准确率</div><div className="text-2xl font-bold text-blue-700 mt-1">{latest.dedupAccuracy}%</div></div>
                      <div className="rounded-xl bg-indigo-50 p-3 text-center"><div className="text-xs text-indigo-600">Tool 命中率</div><div className="text-2xl font-bold text-indigo-700 mt-1">{latest.toolHitRate}%</div></div>
                      <div className="rounded-xl bg-emerald-50 p-3 text-center"><div className="text-xs text-emerald-600">引用忠实度</div><div className="text-2xl font-bold text-emerald-700 mt-1">{latest.citationFaithfulness}%</div></div>
                    </div>
                    {latest.details && (
                      <div className="max-h-64 overflow-y-auto divide-y divide-slate-50 text-xs">
                        {latest.details.map((d: Row, i: number) => (
                          <div key={i} className="py-1.5 flex items-center justify-between gap-2"><span className="text-slate-700 truncate">{d.name}</span><Badge tone={d.pass ? 'green' : 'red'}>{d.pass ? 'PASS' : `期望 ${d.expected} / 实得 ${d.actual}`}</Badge></div>
                        ))}
                      </div>
                    )}
                    {evalHistory.length > 1 && <div className="text-xs text-slate-400 flex items-center gap-1"><Sparkles className="h-3 w-3" />历史运行 {evalHistory.length} 次 · 最近通过率：{evalHistory.slice(-5).map(h => `${h.passedCases}/25`).join(' → ')}</div>}
                  </div>
                );
              })()}
            </Card>
          </div>
        </div>
      )}
    </div>
  );
}
