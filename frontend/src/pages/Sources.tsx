import { useEffect, useRef, useState } from 'react';
import { Download, FlaskConical, Pencil, Plus, RefreshCw, RotateCcw, Search, Trash2, Upload, Zap } from 'lucide-react';
import { api, del, downloadAuth, post, put } from '../api';
import type { Row } from '../types';
import { Badge, Button, Card, Drawer, Empty, Field, Modal, inputCls, statusTone, useToast, fmtTime } from '../components/ui';

export default function Sources() {
  const [sources, setSources] = useState<Row[]>([]);
  const [loading, setLoading] = useState(true);
  const [q, setQ] = useState('');
  const [statusFilter, setStatusFilter] = useState('ALL');
  const [editOpen, setEditOpen] = useState(false);
  const [editing, setEditing] = useState<Row>({ name: '', type: 'RSS', url: '', category: 'AI', baseWeight: 1.0, status: 'ACTIVE', rsshubBase: '' });
  const [saving, setSaving] = useState(false);
  const [testOpen, setTestOpen] = useState(false);
  const [testData, setTestData] = useState<Row | null>(null);
  const [testLoading, setTestLoading] = useState(false);
  const [busyId, setBusyId] = useState<number | null>(null);
  const fileRef = useRef<HTMLInputElement>(null);
  const toast = useToast();

  const load = async () => {
    try { setSources(await api('/sources')); } catch (e: any) { toast(e.message, 'error'); } finally { setLoading(false); }
  };
  useEffect(() => { load(); }, []);

  const openCreate = () => {
    setEditing({ name: '', type: 'RSS', url: '', category: 'AI', baseWeight: 1.0, status: 'ACTIVE', rsshubBase: '' });
    setEditOpen(true);
  };
  const openEdit = (s: Row) => { setEditing({ ...s, rsshubBase: '' }); setEditOpen(true); };

  const save = async () => {
    setSaving(true);
    try {
      let url = editing.url || '';
      if (url.startsWith('/') && editing.rsshubBase) {
        url = editing.rsshubBase.replace(/\/+$/, '') + url;
      }
      const body = { ...editing, url };
      if (editing.id) await put(`/sources/${editing.id}`, body);
      else await post('/sources', body);
      toast('信源已保存');
      setEditOpen(false);
      load();
    } catch (e: any) { toast(e.message, 'error'); } finally { setSaving(false); }
  };

  const remove = async (s: Row) => {
    if (!confirm(`确认删除信源「${s.name}」？已入库文章会保留在归档库。`)) return;
    try { await del(`/sources/${s.id}`); toast('已删除信源'); load(); } catch (e: any) { toast(e.message, 'error'); }
  };

  const testFetch = async (s: Row) => {
    setTestOpen(true); setTestData(null); setTestLoading(true);
    try { setTestData(await post(`/sources/${s.id}/test-fetch`)); }
    catch (e: any) { setTestData({ ok: false, error: e.message, items: [] }); }
    finally { setTestLoading(false); }
  };

  const fetchNow = async (s: Row) => {
    setBusyId(s.id);
    try {
      const r = await post(`/sources/${s.id}/fetch-now`);
      if (!r.ok) toast(`抓取失败：${r.error}`, 'error');
      else toast(r.notModified ? `304 Not Modified，${s.name} 无更新` : `${s.name} 抓取完成：入库 ${r.stats?.fetched ?? 0} 篇，新事件 ${r.stats?.newEvents ?? 0}，去重过滤 ${(r.stats?.urlDedup ?? 0) + (r.stats?.simhashDedup ?? 0) + (r.stats?.ruleFiltered ?? 0)}`);
      load();
    } catch (e: any) { toast(e.message, 'error'); } finally { setBusyId(null); }
  };

  const toggleStatus = async (s: Row) => {
    const next = s.status === 'DISABLED' ? 'ACTIVE' : 'DISABLED';
    try { await put(`/sources/${s.id}`, { status: next }); load(); } catch (e: any) { toast(e.message, 'error'); }
  };

  const importOpml = async (file: File) => {
    const xml = await file.text();
    try { const r = await post('/sources/opml/import', { xml }); toast(`OPML 导入完成：新增 ${r.imported} 个，跳过重复 ${r.skipped} 个`); load(); }
    catch (e: any) { toast(e.message, 'error'); }
  };

  const filtered = sources.filter(s => {
    const okQ = !q || `${s.name} ${s.url} ${s.category}`.toLowerCase().includes(q.toLowerCase());
    const okS = statusFilter === 'ALL' || s.status === statusFilter;
    return okQ && okS;
  });

  const previewUrl = editing.url?.startsWith('/') ? `${(editing.rsshubBase || 'http://localhost:1200').replace(/\/+$/, '')}${editing.url}` : (editing.url || '');

  return (
    <div className="space-y-5">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <div>
          <h2 className="text-xl font-bold text-slate-900">信源管理</h2>
          <p className="text-sm text-slate-500 mt-0.5">RSS / RSSHub / JSON API 订阅配置、抓取预览测试与单源熔断恢复</p>
        </div>
        <div className="flex flex-wrap items-center gap-2">
          <Button variant="outline" size="sm" onClick={() => downloadAuth('/sources/opml/export', 'subscriptions.opml').catch(e => toast(e.message, 'error'))}><Download className="h-3.5 w-3.5" />导出 OPML</Button>
          <Button variant="outline" size="sm" onClick={() => fileRef.current?.click()}><Upload className="h-3.5 w-3.5" />导入 OPML</Button>
          <input ref={fileRef} type="file" accept=".opml,.xml" className="hidden" onChange={e => { const f = e.target.files?.[0]; if (f) importOpml(f); e.target.value = ''; }} />
          <Button size="sm" onClick={openCreate}><Plus className="h-4 w-4" />新增信源</Button>
        </div>
      </div>

      <Card>
        <div className="flex flex-wrap items-center gap-3 mb-4">
          <div className="relative flex-1 min-w-[220px] max-w-sm">
            <Search className="absolute left-3 top-2.5 h-4 w-4 text-slate-400" />
            <input className={`${inputCls} pl-9`} placeholder="搜索名称、URL 或分类…" value={q} onChange={e => setQ(e.target.value)} />
          </div>
          <select className={`${inputCls} w-40`} value={statusFilter} onChange={e => setStatusFilter(e.target.value)}>
            <option value="ALL">全部状态</option>
            <option value="ACTIVE">正常 ACTIVE</option>
            <option value="CIRCUIT_OPEN">熔断 CIRCUIT_OPEN</option>
            <option value="DISABLED">停用 DISABLED</option>
          </select>
          <Button variant="ghost" size="sm" onClick={load}><RefreshCw className="h-3.5 w-3.5" />刷新</Button>
        </div>

        {loading ? <div className="py-16 text-center text-sm text-slate-400">加载信源…</div> : filtered.length === 0 ? <Empty text="没有匹配的信源" /> : (
          <div className="overflow-x-auto -mx-5 px-5">
            <table className="w-full text-sm text-left min-w-[980px]">
              <thead><tr className="text-xs text-slate-400 border-b border-slate-100">
                <th className="py-2.5 pr-3 font-medium">信源名称</th><th className="py-2.5 px-2 font-medium">类型 / 分类</th><th className="py-2.5 px-2 font-medium">权重</th><th className="py-2.5 px-2 font-medium">最近抓取</th><th className="py-2.5 px-2 font-medium">健康状态</th><th className="py-2.5 pl-2 font-medium text-right">操作</th>
              </tr></thead>
              <tbody className="divide-y divide-slate-50">
                {filtered.map(s => (
                  <tr key={s.id} className="hover:bg-slate-50/70">
                    <td className="py-3 pr-3 max-w-[300px]">
                      <div className="font-medium text-slate-800 truncate">{s.name}</div>
                      <div className="text-xs text-slate-400 font-mono truncate mt-0.5" title={s.url}>{s.url}</div>
                    </td>
                    <td className="py-3 px-2">
                      <Badge tone={s.type === 'RSS' ? 'indigo' : 'blue'}>{s.type}</Badge>
                      <span className="ml-2 text-xs text-slate-500">{s.category}</span>
                    </td>
                    <td className="py-3 px-2 text-slate-600">{Number(s.baseWeight).toFixed(2)}</td>
                    <td className="py-3 px-2 text-xs text-slate-500 whitespace-nowrap">{fmtTime(s.lastFetchedAt)}</td>
                    <td className="py-3 px-2">
                      <div className="flex items-center gap-1.5">
                        <Badge tone={statusTone(s.status)}>{s.status}</Badge>
                        {s.failCount > 0 && <span className="text-xs text-rose-600">失败 {s.failCount}</span>}
                      </div>
                    </td>
                    <td className="py-3 pl-2 text-right whitespace-nowrap space-x-1">
                      <Button size="sm" variant="ghost" onClick={() => testFetch(s)} title="测试抓取预览（不入库）"><FlaskConical className="h-3.5 w-3.5" />测试</Button>
                      <Button size="sm" variant="ghost" loading={busyId === s.id} onClick={() => fetchNow(s)} title="立即抓取并跑流水线"><Zap className="h-3.5 w-3.5" />抓取</Button>
                      {(s.failCount > 0 || s.status === 'CIRCUIT_OPEN') && <Button size="sm" variant="ghost" onClick={() => post(`/sources/${s.id}/reset-circuit`).then(() => { toast('熔断已复位'); load(); })} title="复位熔断"><RotateCcw className="h-3.5 w-3.5" />复位</Button>}
                      <Button size="sm" variant="ghost" onClick={() => toggleStatus(s)}>{s.status === 'DISABLED' ? '启用' : '停用'}</Button>
                      <Button size="sm" variant="ghost" onClick={() => openEdit(s)}><Pencil className="h-3.5 w-3.5" /></Button>
                      <Button size="sm" variant="ghost" onClick={() => remove(s)} className="text-rose-500 hover:text-rose-700"><Trash2 className="h-3.5 w-3.5" /></Button>
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </Card>

      <Modal open={editOpen} onClose={() => setEditOpen(false)} title={editing.id ? '编辑信源' : '新增信源'}
        footer={<><Button variant="ghost" onClick={() => setEditOpen(false)}>取消</Button><Button loading={saving} onClick={save}>保存信源</Button></>}>
        <div className="grid grid-cols-2 gap-4">
          <Field label="信源名称" className="col-span-2"><input className={inputCls} value={editing.name || ''} onChange={e => setEditing({ ...editing, name: e.target.value })} placeholder="例如：OpenAI Blog" /></Field>
          <Field label="类型">
            <select className={inputCls} value={editing.type} onChange={e => setEditing({ ...editing, type: e.target.value })}>
              <option value="RSS">RSS / Atom / RSSHub</option>
              <option value="JSON_API">JSON API (Feed / 自定义)</option>
            </select>
          </Field>
          <Field label="分类标签"><input className={inputCls} value={editing.category || ''} onChange={e => setEditing({ ...editing, category: e.target.value })} placeholder="AI / 后端 / 硬件" /></Field>
          <Field label="信源 URL 或 RSSHub 路由" className="col-span-2" hint="填入以 / 开头的 RSSHub 路由时，自动拼接下方 RSSHub 实例地址">
            <input className={`${inputCls} font-mono text-xs`} value={editing.url || ''} onChange={e => setEditing({ ...editing, url: e.target.value })} placeholder="https://... 或 /github/trending/daily" />
          </Field>
          <Field label="RSSHub 实例地址（可选）"><input className={`${inputCls} font-mono text-xs`} value={editing.rsshubBase || ''} onChange={e => setEditing({ ...editing, rsshubBase: e.target.value })} placeholder="http://localhost:1200" /></Field>
          <Field label="基础信源权重"><input type="number" step="0.1" min="0.1" max="3" className={inputCls} value={editing.baseWeight ?? 1} onChange={e => setEditing({ ...editing, baseWeight: Number(e.target.value) })} /></Field>
          <div className="col-span-2 text-xs rounded-lg bg-indigo-50/70 text-indigo-800 p-3 break-all">实际抓取地址：<span className="font-mono">{previewUrl}</span></div>
        </div>
      </Modal>

      <Drawer open={testOpen} onClose={() => setTestOpen(false)} title="测试抓取预览（仅解析前 5 条，不写入数据库）">
        {testLoading ? <div className="py-20 text-center text-sm text-slate-400">正在实时请求信源并解析…</div> : testData && (
          <div className="space-y-4">
            <div className={`rounded-lg p-3.5 text-sm ${testData.ok ? 'bg-emerald-50 text-emerald-800' : 'bg-rose-50 text-rose-700'}`}>
              <div className="flex items-center justify-between font-medium"><span>{testData.ok ? '抓取与解析成功' : '抓取失败'}</span><span className="text-xs font-mono">耗时 {testData.elapsedMs} ms</span></div>
              {testData.error && <p className="mt-1.5 text-xs break-all">{testData.error}</p>}
              {testData.notModified && <p className="mt-1 text-xs">服务端返回 304，内容未变化</p>}
            </div>
            <div className="space-y-3">
              {(testData.items || []).map((it: Row, i: number) => (
                <div key={i} className="rounded-xl border border-slate-200 p-4 space-y-2">
                  <div className="flex items-start justify-between gap-3">
                    <a href={it.url} target="_blank" rel="noreferrer" className="font-medium text-sm text-slate-900 hover:text-indigo-600 leading-snug">{it.title}</a>
                    <Badge tone={it.dedupStatus === 'NEW' ? 'green' : 'amber'}>{it.dedupStatus === 'NEW' ? '未入库' : it.dedupStatus === 'URL_DUPLICATE' ? 'URL 已存在' : 'SimHash 近似重复'}</Badge>
                  </div>
                  <p className="text-xs text-slate-600 leading-relaxed">{it.excerpt || '(空摘要)'}</p>
                  <div className="text-[11px] text-slate-400">{it.publishedAt || '无发布时间'}</div>
                </div>
              ))}
            </div>
          </div>
        )}
      </Drawer>
    </div>
  );
}
