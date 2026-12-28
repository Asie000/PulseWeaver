import { useEffect, useState } from 'react';
import { Copy, Eye, EyeOff, KeyRound, RefreshCw, Save, ShieldCheck, Wifi } from 'lucide-react';
import { api, post, put } from '../api';
import type { Row } from '../types';
import { Badge, Button, Card, Field, cn, inputCls, statusTone, useToast } from '../components/ui';

const SLOTS: Array<{ key: string; title: string; desc: string }> = [
  { key: 'fast', title: '快模型（打分 / 增量判定）', desc: '用于低延迟价值打分、分类与旧事件实质性进展判断' },
  { key: 'main', title: '主力模型（摘要 / Agent 对话）', desc: '严格 JSON 结构化摘要与多步 Tool Calling 推理' },
  { key: 'fallback', title: '备用降级模型', desc: '主力模型超时、429 限流或 5xx 时自动切换' },
  { key: 'embedding', title: 'Embedding 模型', desc: '72 小时窗口事件聚类向量；未配置时自动使用本地确定性向量' }
];

export default function Settings() {
  const [models, setModels] = useState<Row>({});
  const [budget, setBudget] = useState<Row>({});
  const [usage, setUsage] = useState<Row>({});
  const [channel, setChannel] = useState<Row>({});
  const [mcp, setMcp] = useState<Row>({});
  const [showToken, setShowToken] = useState(false);
  const [savingModels, setSavingModels] = useState(false);
  const [savingChannel, setSavingChannel] = useState(false);
  const [testingSlot, setTestingSlot] = useState('');
  const [testingChannel, setTestingChannel] = useState(false);
  const [testResults, setTestResults] = useState<Row>({});
  const toast = useToast();

  const load = async () => {
    try {
      const [m, c, mc] = await Promise.all([api('/settings/models'), api('/settings/channel'), api('/settings/mcp')]);
      setModels(m); setBudget(m.budget || {}); setUsage(m.usage || {}); setChannel(c); setMcp(mc);
    } catch (e: any) { toast(e.message, 'error'); }
  };
  useEffect(() => { load(); }, []);

  const updateSlot = (slot: string, field: string, value: any) => {
    setModels(prev => ({ ...prev, [slot]: { ...prev[slot], [field]: value } }));
  };

  const saveModels = async () => {
    setSavingModels(true);
    try {
      const payload: Row = { budget };
      for (const s of SLOTS) {
        const m = models[s.key] || {};
        payload[s.key] = { baseUrl: m.baseUrl, model: m.model, timeoutSeconds: m.timeoutSeconds, inputPricePerMillion: m.inputPricePerMillion, outputPricePerMillion: m.outputPricePerMillion, apiKey: m.apiKey || '' };
      }
      const saved = await put('/settings/models', payload);
      setModels(saved); setBudget(saved.budget || {}); setUsage(saved.usage || {});
      toast('模型池与成本护栏已保存（API Key 已 AES-GCM 加密入库）');
    } catch (e: any) { toast(e.message, 'error'); } finally { setSavingModels(false); }
  };

  const testModel = async (slot: string) => {
    setTestingSlot(slot);
    try {
      const r = await post('/settings/models/test', { slot });
      setTestResults(prev => ({ ...prev, [slot]: r }));
      toast(r.message, r.ok ? 'success' : 'error');
    } catch (e: any) { toast(e.message, 'error'); } finally { setTestingSlot(''); }
  };

  const saveChannel = async () => {
    setSavingChannel(true);
    try {
      const c = await put('/settings/channel', {
        enabled: channel.enabled, appId: channel.appId, domain: channel.domain,
        appSecret: channel.appSecret || '', encryptKey: channel.encryptKey || '', verificationToken: channel.verificationToken || ''
      });
      setChannel(c);
      toast('飞书配置已保存，长连接已重连');
    } catch (e: any) { toast(e.message, 'error'); } finally { setSavingChannel(false); }
  };

  const copyText = (text: string, label: string) => {
    navigator.clipboard?.writeText(text).then(() => toast(`${label}已复制`)).catch(() => toast('复制失败，请手动复制', 'info'));
  };

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-xl font-bold text-slate-900">模型与系统设置</h2>
          <p className="text-sm text-slate-500 mt-0.5">多模型路由池、Token 预算护栏、飞书长连接凭证与 MCP Server 接入</p>
        </div>
        <Button size="sm" loading={savingModels} onClick={saveModels}><Save className="h-4 w-4" />保存模型与预算配置</Button>
      </div>

      <div className="grid grid-cols-1 lg:grid-cols-2 gap-5">
        {SLOTS.map(s => {
          const m = models[s.key] || {};
          return (
            <Card key={s.key} title={s.title} subtitle={s.desc}
              actions={<div className="flex items-center gap-2"><Badge tone={m.hasApiKey ? 'green' : 'slate'}>{m.hasApiKey ? '已配置 Key' : '未配置（走本地降级）'}</Badge><Button size="sm" variant="outline" loading={testingSlot === s.key} onClick={() => testModel(s.key)}>测试连接</Button></div>}>
              <div className="grid grid-cols-2 gap-3">
                <Field label="Base URL" className="col-span-2"><input className={`${inputCls} font-mono text-xs`} value={m.baseUrl || ''} onChange={e => updateSlot(s.key, 'baseUrl', e.target.value)} placeholder="https://api.openai.com/v1" /></Field>
                <Field label="Model Name"><input className={`${inputCls} font-mono text-xs`} value={m.model || ''} onChange={e => updateSlot(s.key, 'model', e.target.value)} /></Field>
                <Field label="超时时间（秒）"><input type="number" min="3" max="300" className={inputCls} value={m.timeoutSeconds ?? 45} onChange={e => updateSlot(s.key, 'timeoutSeconds', Number(e.target.value))} /></Field>
                <Field label="API Key" className="col-span-2" hint={`已保存密钥：${m.apiKeyMasked || '无'}（留空则保留原密钥不变）`}>
                  <input type="password" autoComplete="new-password" className={`${inputCls} font-mono text-xs`} placeholder="输入新 API Key，留空保持不变" value={m.apiKey || ''} onChange={e => updateSlot(s.key, 'apiKey', e.target.value)} />
                </Field>
              </div>
              {testResults[s.key] && <div className={cn('mt-3 rounded-lg px-3 py-2 text-xs', testResults[s.key].ok ? 'bg-emerald-50 text-emerald-700' : 'bg-rose-50 text-rose-700')}>{testResults[s.key].message}（{testResults[s.key].latencyMs} ms）</div>}
            </Card>
          );
        })}
      </div>

      <Card title="Token 成本与预算护栏" subtitle="达到每日预算上限后按设定动作自动降级或暂停低分摘要，避免账单失控">
        <div className="grid grid-cols-1 md:grid-cols-4 gap-4 items-end mb-4">
          <div className="md:col-span-4 flex flex-wrap gap-4 text-xs text-slate-600 bg-slate-50 rounded-lg px-3.5 py-2.5">
            <span>今日已用：<b>{(Number(usage.tokensIn || 0) + Number(usage.tokensOut || 0)).toLocaleString()}</b> tokens（{usage.budgetUsagePercent ?? 0}%）</span>
            <span>本月已用：<b>{Number(usage.monthlyTokens || 0).toLocaleString()}</b> tokens（{usage.monthlyBudgetUsagePercent ?? 0}%）</span>
            <span>今日预估费用：¥{usage.estimatedCost ?? 0}</span>
          </div>
        </div>
        <div className="grid grid-cols-1 md:grid-cols-4 gap-4 items-end">
          <Field label="每日 Token 预算上限"><input type="number" className={inputCls} value={budget.dailyTokenBudget ?? 1000000} onChange={e => setBudget({ ...budget, dailyTokenBudget: Number(e.target.value) })} /></Field>
          <Field label="每月 Token 预算上限"><input type="number" className={inputCls} value={budget.monthlyTokenBudget ?? 20000000} onChange={e => setBudget({ ...budget, monthlyTokenBudget: Number(e.target.value) })} /></Field>
          <Field label="超额动作">
            <select className={inputCls} value={budget.overBudgetAction || 'PAUSE_LOW_SCORE'} onChange={e => setBudget({ ...budget, overBudgetAction: e.target.value })}>
              <option value="PAUSE_LOW_SCORE">暂停低分事件摘要</option><option value="FAST_ONLY">全部降级为快模型</option><option value="PAUSE_ALL">暂停全部摘要</option>
            </select>
          </Field>
          <Field label="低分判定阈值"><input type="number" step="0.5" className={inputCls} value={budget.lowScoreThreshold ?? 7} onChange={e => setBudget({ ...budget, lowScoreThreshold: Number(e.target.value) })} /></Field>
        </div>
      </Card>

      <div className="grid grid-cols-1 lg:grid-cols-2 gap-5">
        <Card title="飞书机器人通道配置（官方 Java SDK WebSocket 长连接）"
          subtitle="免公网回调域名；App Secret 使用环境主密钥 AES-GCM 加密存储"
          actions={<div className="flex items-center gap-2"><Badge tone={statusTone(channel.wsStatus?.wsStatus)}>{channel.wsStatus?.wsStatus || 'STOPPED'}</Badge><Button size="sm" variant="outline" loading={testingChannel} onClick={() => { setTestingChannel(true); post('/settings/channel/test').then(r => { toast(r.message, r.ok ? 'success' : 'info'); }).finally(() => setTestingChannel(false)); }}><Wifi className="h-3.5 w-3.5" />测试凭证</Button></div>}>
          <div className="space-y-4">
            <div className="flex items-center justify-between rounded-lg bg-slate-50 px-3.5 py-3">
              <div className="text-xs font-medium text-slate-700">启用长连接与消息事件监听</div>
              <input type="checkbox" className="accent-indigo-600 h-4 w-4" checked={!!channel.enabled} onChange={e => setChannel({ ...channel, enabled: e.target.checked })} />
            </div>
            <div className="grid grid-cols-2 gap-3">
              <Field label="App ID"><input className={`${inputCls} font-mono text-xs`} value={channel.appId || ''} onChange={e => setChannel({ ...channel, appId: e.target.value })} placeholder="cli_xxxxxxxxxxxx" /></Field>
              <Field label="开放平台域名"><input className={`${inputCls} font-mono text-xs`} value={channel.domain || 'https://open.feishu.cn'} onChange={e => setChannel({ ...channel, domain: e.target.value })} /></Field>
              <Field label="App Secret" className="col-span-2" hint={channel.appSecretMasked ? `已保存：${channel.appSecretMasked}` : ''}><input type="password" className={`${inputCls} font-mono text-xs`} value={channel.appSecret || ''} placeholder="留空保持不变" onChange={e => setChannel({ ...channel, appSecret: e.target.value })} /></Field>
              <Field label="Encrypt Key（可选）"><input type="password" className={`${inputCls} font-mono text-xs`} value={channel.encryptKey || ''} placeholder={channel.encryptKeyMasked || '留空保持不变'} onChange={e => setChannel({ ...channel, encryptKey: e.target.value })} /></Field>
              <Field label="Verification Token（可选）"><input type="password" className={`${inputCls} font-mono text-xs`} value={channel.verificationToken || ''} placeholder={channel.verificationTokenMasked || '留空保持不变'} onChange={e => setChannel({ ...channel, verificationToken: e.target.value })} /></Field>
            </div>
            {channel.wsStatus?.lastError && <div className="text-xs text-rose-600 bg-rose-50 rounded-lg p-2.5">{channel.wsStatus.lastError}</div>}
            <div className="flex flex-wrap items-center gap-2">
              <Button size="sm" loading={savingChannel} onClick={saveChannel}><Save className="h-3.5 w-3.5" />保存并重连长连接</Button>
              <Button size="sm" variant="ghost" onClick={() => post('/settings/channel/reload').then(() => load())}><RefreshCw className="h-3.5 w-3.5" />重连状态</Button>
            </div>
            <div className="text-[11px] text-slate-500 bg-blue-50/70 rounded-lg p-3 leading-relaxed">
              飞书后台需开启「机器人」能力，事件订阅方式选「使用长连接接收事件」，订阅 <code>im.message.receive_v1</code> 并开启卡片回传交互权限。未配置真实凭证时，所有后台测试均可使用 MOCK 通道完整体验。
            </div>
          </div>
        </Card>

        <Card title="MCP Server（Streamable HTTP / JSON-RPC 2.0）" subtitle="标准 MCP 客户端可直接挂载以下端点调用 6 个情报工具"
          actions={<Button size="sm" variant="outline" onClick={() => post('/settings/mcp/rotate').then(setMcp).then(() => toast('MCP Token 已轮换')).catch(e => toast(e.message, 'error'))}><KeyRound className="h-3.5 w-3.5" />轮换 Token</Button>}>
          <div className="space-y-4">
            <Field label="MCP 端点 URL"><input readOnly className={`${inputCls} font-mono text-xs bg-slate-50`} value={`${window.location.origin}${mcp.endpoint || '/mcp'}`} /></Field>
            <Field label="Bearer 鉴权 Token">
              <div className="flex gap-2">
                <input readOnly className={`${inputCls} font-mono text-xs bg-slate-50`} value={showToken ? (mcp.bearerToken || '') : '••••••••••••••••••••••••'} />
                <Button size="sm" variant="outline" onClick={() => setShowToken(!showToken)}>{showToken ? <EyeOff className="h-3.5 w-3.5" /> : <Eye className="h-3.5 w-3.5" />}</Button>
                <Button size="sm" variant="outline" onClick={() => copyText(mcp.bearerToken || '', 'MCP Token ')}><Copy className="h-3.5 w-3.5" /></Button>
              </div>
            </Field>
            <div className="rounded-xl bg-slate-900 text-slate-100 p-3 font-mono text-[11px] overflow-x-auto relative">
              <pre>{`curl -X POST ${window.location.origin}${mcp.endpoint || '/mcp'} \\\n  -H "Authorization: Bearer ${showToken ? mcp.bearerToken : '<TOKEN>'}" \\\n  -H "Content-Type: application/json" \\\n  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'`}</pre>
            </div>
            <div>
              <div className="text-xs font-medium text-slate-700 mb-2 flex items-center gap-1.5"><ShieldCheck className="h-3.5 w-3.5 text-emerald-500" />已挂载工具（{mcp.tools?.length || 0}）· 写操作默认 Human-in-the-Loop</div>
              <div className="grid grid-cols-1 gap-1.5">
                {(mcp.tools || []).map((t: Row) => (
                  <div key={t.name} className="rounded-lg bg-slate-50 px-3 py-2 text-xs"><span className="font-mono font-semibold text-indigo-700">{t.name}</span><span className="text-slate-500 ml-2 text-[11px] line-clamp-1 inline">{t.description}</span></div>
                ))}
              </div>
            </div>
          </div>
        </Card>
      </div>
    </div>
  );
}
