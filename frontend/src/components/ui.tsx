import React, { createContext, useCallback, useContext, useState } from 'react';
import { X, Loader2, AlertCircle, CheckCircle2, Info } from 'lucide-react';
import type { Row } from '../types';

export function cn(...classes: (string | false | null | undefined)[]) {
  return classes.filter(Boolean).join(' ');
}

export function Button({ children, variant = 'default', size = 'md', loading = false, className, disabled, ...rest }:
  React.ButtonHTMLAttributes<HTMLButtonElement> & { variant?: 'default' | 'secondary' | 'ghost' | 'danger' | 'outline'; size?: 'sm' | 'md'; loading?: boolean }) {
  const styles: Record<string, string> = {
    default: 'bg-indigo-600 text-white hover:bg-indigo-700 shadow-sm',
    secondary: 'bg-slate-800 text-white hover:bg-slate-900',
    ghost: 'text-slate-600 hover:bg-slate-100 hover:text-slate-900',
    danger: 'bg-rose-50 text-rose-700 hover:bg-rose-100 border border-rose-200',
    outline: 'bg-white text-slate-700 hover:bg-slate-50 border border-slate-300 shadow-sm'
  };
  return (
    <button disabled={disabled || loading}
      className={cn('inline-flex items-center justify-center gap-1.5 rounded-lg font-medium transition-colors cursor-pointer disabled:opacity-50 disabled:cursor-not-allowed',
        size === 'sm' ? 'px-2.5 py-1.5 text-xs' : 'px-3.5 py-2 text-sm', styles[variant], className)} {...rest}>
      {loading && <Loader2 className="h-3.5 w-3.5 animate-spin" />}
      {children}
    </button>
  );
}

export function Badge({ children, tone = 'slate', className }: { children: React.ReactNode; tone?: 'slate' | 'blue' | 'green' | 'amber' | 'red' | 'indigo' | 'purple'; className?: string }) {
  const tones: Record<string, string> = {
    slate: 'bg-slate-100 text-slate-700 ring-slate-200',
    blue: 'bg-blue-50 text-blue-700 ring-blue-200',
    green: 'bg-emerald-50 text-emerald-700 ring-emerald-200',
    amber: 'bg-amber-50 text-amber-700 ring-amber-200',
    red: 'bg-rose-50 text-rose-700 ring-rose-200',
    indigo: 'bg-indigo-50 text-indigo-700 ring-indigo-200',
    purple: 'bg-purple-50 text-purple-700 ring-purple-200'
  };
  return <span className={cn('inline-flex items-center gap-1 rounded-full px-2 py-0.5 text-xs font-medium ring-1 ring-inset whitespace-nowrap', tones[tone], className)}>{children}</span>;
}

export function statusTone(status?: string): 'slate' | 'blue' | 'green' | 'amber' | 'red' | 'indigo' | 'purple' {
  switch (status) {
    case 'ACTIVE': case 'SENT': case 'SUMMARIZED': case 'SUCCESS': case 'RUNNING': return 'green';
    case 'NEW': case 'STARTING': return 'blue';
    case 'PENDING_DELTA': case 'SCORED': case 'CLUSTERED': case 'STARTING ': return 'amber';
    case 'CIRCUIT_OPEN': case 'FAILED': case 'NOISE': case 'ERROR': case 'DUPLICATE': return 'red';
    case 'DIGEST': return 'indigo';
    case 'BREAKING': return 'red';
    default: return 'slate';
  }
}

export function scoreTone(score: number) {
  if (score >= 9) return 'bg-rose-600 text-white';
  if (score >= 7.5) return 'bg-amber-500 text-white';
  if (score >= 5) return 'bg-indigo-600 text-white';
  return 'bg-slate-500 text-white';
}

export function Card({ children, className, title, subtitle, actions }: { children: React.ReactNode; className?: string; title?: React.ReactNode; subtitle?: React.ReactNode; actions?: React.ReactNode }) {
  return (
    <div className={cn('bg-white rounded-xl border border-slate-200/80 shadow-sm', className)}>
      {(title || actions) && (
        <div className="flex flex-wrap items-center justify-between gap-2 px-5 py-4 border-b border-slate-100">
          <div>
            {title && <h3 className="font-semibold text-slate-900 text-[15px]">{title}</h3>}
            {subtitle && <p className="text-xs text-slate-500 mt-0.5">{subtitle}</p>}
          </div>
          {actions && <div className="flex items-center gap-2">{actions}</div>}
        </div>
      )}
      <div className="p-5">{children}</div>
    </div>
  );
}

export function Switch({ checked, onChange, label }: { checked: boolean; onChange: (v: boolean) => void; label?: string }) {
  return (
    <label className="inline-flex items-center gap-2 cursor-pointer select-none">
      <button type="button" onClick={(e) => { e.stopPropagation(); onChange(!checked); }}
        className={cn('relative inline-flex h-5 w-9 shrink-0 items-center rounded-full transition-colors', checked ? 'bg-indigo-600' : 'bg-slate-300')}>
        <span className={cn('inline-block h-3.5 w-3.5 transform rounded-full bg-white shadow transition-transform', checked ? 'translate-x-[18px]' : 'translate-x-0.5')} />
      </button>
      {label && <span className="text-xs text-slate-600">{label}</span>}
    </label>
  );
}

export function Modal({ open, onClose, title, children, width = 'max-w-2xl', footer }: { open: boolean; onClose: () => void; title: React.ReactNode; children: React.ReactNode; width?: string; footer?: React.ReactNode }) {
  if (!open) return null;
  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-slate-900/40 backdrop-blur-[2px] p-4" onMouseDown={onClose}>
      <div className={cn('w-full bg-white rounded-2xl shadow-2xl max-h-[90vh] flex flex-col animate-fade', width)} onMouseDown={e => e.stopPropagation()}>
        <div className="flex items-center justify-between px-6 py-4 border-b border-slate-100">
          <h3 className="text-base font-semibold text-slate-900">{title}</h3>
          <button onClick={onClose} className="p-1.5 rounded-lg hover:bg-slate-100 text-slate-400 hover:text-slate-600"><X className="h-5 w-5" /></button>
        </div>
        <div className="p-6 overflow-y-auto flex-1">{children}</div>
        {footer && <div className="px-6 py-3.5 border-t border-slate-100 bg-slate-50/70 rounded-b-2xl flex items-center justify-end gap-2">{footer}</div>}
      </div>
    </div>
  );
}

export function Drawer({ open, onClose, title, children, width = 'max-w-2xl' }: { open: boolean; onClose: () => void; title: React.ReactNode; children: React.ReactNode; width?: string }) {
  if (!open) return null;
  return (
    <div className="fixed inset-0 z-40 flex justify-end bg-slate-900/30 backdrop-blur-[1px]" onClick={onClose}>
      <div className={cn('w-full h-full bg-white shadow-2xl flex flex-col animate-fade', width)} onClick={e => e.stopPropagation()}>
        <div className="flex items-center justify-between px-6 py-4 border-b border-slate-100 bg-slate-50/50">
          <h3 className="font-semibold text-slate-900 pr-4 line-clamp-2">{title}</h3>
          <button onClick={onClose} className="p-1.5 rounded-lg hover:bg-slate-200 text-slate-400"><X className="h-5 w-5" /></button>
        </div>
        <div className="flex-1 overflow-y-auto p-6">{children}</div>
      </div>
    </div>
  );
}

export function Field({ label, hint, children, className }: { label: React.ReactNode; hint?: string; children: React.ReactNode; className?: string }) {
  return (
    <div className={className}>
      <label className="block text-xs font-medium text-slate-700 mb-1.5">{label}</label>
      {children}
      {hint && <p className="text-[11px] text-slate-400 mt-1">{hint}</p>}
    </div>
  );
}

export const inputCls = 'w-full rounded-lg border border-slate-300 bg-white px-3 py-2 text-sm text-slate-800 placeholder:text-slate-400';

export function Empty({ text = '暂无数据' }: { text?: string }) {
  return <div className="py-12 text-center text-sm text-slate-400">{text}</div>;
}

// Safe inline markdown renderer (React elements, no dangerouslySetInnerHTML)
export function InlineMd({ text }: { text: string }) {
  const cleanText = String(text ?? '').replace(/<font[^>]*>/gi, '').replace(/<\/font>/gi, '');
  const parts = cleanText.split(/(\*\*[^*]+\*\*|\[[^\]]+\]\(https?:\/\/[^)\s]+\))/g);
  return <>
    {parts.map((p, i) => {
      if (p.startsWith('**') && p.endsWith('**')) return <strong key={i} className="font-semibold text-slate-900">{p.slice(2, -2)}</strong>;
      const m = p.match(/^\[([^\]]+)\]\((https?:\/\/[^)]+)\)$/);
      if (m) return <a key={i} href={m[2]} target="_blank" rel="noreferrer" className="text-indigo-600 hover:underline break-all">{m[1]}</a>;
      return <React.Fragment key={i}>{p}</React.Fragment>;
    })}
  </>;
}

export function MarkdownLite({ text, className }: { text?: string; className?: string }) {
  const lines = String(text ?? '').split('\n');
  return (
    <div className={cn('text-sm leading-relaxed space-y-1.5 text-slate-700', className)}>
      {lines.map((line, idx) => {
        const t = line.trim();
        if (!t) return <div key={idx} className="h-1" />;
        if (t.startsWith('• ') || t.startsWith('- ') || t.startsWith('* ')) {
          return <div key={idx} className="flex gap-2 pl-1"><span className="text-indigo-500 mt-0.5">•</span><div className="flex-1"><InlineMd text={t.slice(2)} /></div></div>;
        }
        if (t.startsWith('> ')) return <div key={idx} className="border-l-2 border-slate-300 pl-3 text-xs text-slate-500 italic"><InlineMd text={t.slice(2)} /></div>;
        if (t.includes('<font')) return <p key={idx} className="text-xs text-slate-500 break-words"><InlineMd text={line} /></p>;
        return <p key={idx} className="break-words"><InlineMd text={line} /></p>;
      })}
    </div>
  );
}

export function JsonBlock({ data }: { data: any }) {
  let text = typeof data === 'string' ? data : JSON.stringify(data, null, 2);
  return <pre className="mt-2 rounded-lg bg-slate-900 text-slate-100 text-xs p-3 overflow-x-auto max-h-64 leading-relaxed font-mono">{text}</pre>;
}

type ToastItem = { id: number; message: string; type: 'success' | 'error' | 'info' };
const ToastCtx = createContext<(message: string, type?: ToastItem['type']) => void>(() => {});
export const useToast = () => useContext(ToastCtx);

export function ToastProvider({ children }: { children: React.ReactNode }) {
  const [items, setItems] = useState<ToastItem[]>([]);
  const push = useCallback((message: string, type: ToastItem['type'] = 'success') => {
    const id = Date.now() + Math.random();
    setItems(prev => [...prev.slice(-4), { id, message, type }]);
    setTimeout(() => setItems(prev => prev.filter(i => i.id !== id)), type === 'error' ? 6000 : 4000);
  }, []);
  return (
    <ToastCtx.Provider value={push}>
      {children}
      <div className="fixed bottom-5 right-5 z-[100] space-y-2 w-80">
        {items.map(t => (
          <div key={t.id} className={cn('flex items-start gap-2.5 rounded-xl border bg-white p-3.5 shadow-lg text-sm animate-fade',
            t.type === 'error' ? 'border-rose-200' : t.type === 'success' ? 'border-emerald-200' : 'border-blue-200')}>
            {t.type === 'error' ? <AlertCircle className="h-4 w-4 text-rose-500 shrink-0 mt-0.5" /> :
              t.type === 'success' ? <CheckCircle2 className="h-4 w-4 text-emerald-500 shrink-0 mt-0.5" /> :
                <Info className="h-4 w-4 text-blue-500 shrink-0 mt-0.5" />}
            <div className="text-slate-700 text-xs leading-relaxed break-words flex-1">{t.message}</div>
          </div>
        ))}
      </div>
    </ToastCtx.Provider>
  );
}

export function fmtTime(epochOrIso: any) {
  if (!epochOrIso) return '-';
  const d = typeof epochOrIso === 'number' ? new Date(epochOrIso) : new Date(epochOrIso);
  if (isNaN(d.getTime())) return String(epochOrIso);
  return d.toLocaleString('zh-CN', { month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit' });
}
