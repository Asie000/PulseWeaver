const TOKEN_KEY = 'pw_token';

export function getToken(): string | null {
  return localStorage.getItem(TOKEN_KEY);
}

export function setToken(token: string | null) {
  if (token) localStorage.setItem(TOKEN_KEY, token);
  else localStorage.removeItem(TOKEN_KEY);
}

async function parseResponse(res: Response) {
  const text = await res.text();
  let body: any = null;
  try { body = text ? JSON.parse(text) : null; } catch { body = { message: text || res.statusText }; }
  if (res.status === 401) {
    if (!location.hash.includes('login')) {
      setToken(null);
      window.dispatchEvent(new Event('pw-unauthorized'));
    }
    throw new Error(body?.message || '未登录或登录已过期');
  }
  if (!res.ok || (body && typeof body.code === 'number' && body.code !== 0)) {
    throw new Error(body?.message || `请求失败 (${res.status})`);
  }
  return body && typeof body === 'object' && 'data' in body && 'code' in body ? body.data : body;
}

export async function api<T = any>(path: string, options: RequestInit = {}): Promise<T> {
  const headers: Record<string, string> = { ...(options.headers as Record<string, string>) };
  const token = getToken();
  if (token) headers['Authorization'] = `Bearer ${token}`;
  if (options.body !== undefined && !(options.body instanceof FormData) && !headers['Content-Type']) {
    headers['Content-Type'] = 'application/json';
  }
  const res = await fetch(path.startsWith('/api') || path.startsWith('/mcp') ? path : `/api/v1${path}`, {
    ...options,
    headers
  });
  return parseResponse(res) as Promise<T>;
}

export function post<T = any>(path: string, body?: any): Promise<T> {
  return api<T>(path, { method: 'POST', body: body !== undefined ? JSON.stringify(body) : '{}' });
}

export function put<T = any>(path: string, body?: any): Promise<T> {
  return api<T>(path, { method: 'PUT', body: JSON.stringify(body ?? {}) });
}

export function patch<T = any>(path: string, body?: any): Promise<T> {
  return api<T>(path, { method: 'PATCH', body: JSON.stringify(body ?? {}) });
}

export function del<T = any>(path: string): Promise<T> {
  return api<T>(path, { method: 'DELETE' });
}

export async function downloadAuth(path: string, fallbackFilename: string) {
  const res = await fetch(`/api/v1${path}`, { headers: { Authorization: `Bearer ${getToken() || ''}` } });
  if (res.status === 401) {
    if (!location.hash.includes('login')) {
      setToken(null);
      window.dispatchEvent(new Event('pw-unauthorized'));
    }
    throw new Error('未登录或登录已过期');
  }
  if (!res.ok) {
    let msg = `下载失败 (${res.status})`;
    try {
      const body = await res.json();
      if (body && body.message) msg = body.message;
    } catch { /* non-JSON error body, keep status message */ }
    throw new Error(msg);
  }
  const blob = await res.blob();
  const cd = res.headers.get('Content-Disposition') || '';
  let filename = fallbackFilename;
  const star = cd.match(/filename\*\s*=\s*[^']*'[^']*'([^;]+)/i);
  if (star) {
    try {
      const decoded = decodeURIComponent(star[1].trim().replace(/^"|"$/g, ''));
      if (decoded) filename = decoded;
    } catch { /* malformed percent-encoding, fallback */ }
  } else {
    const m = cd.match(/filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;]+)/i);
    const raw = m ? (m[1] || m[2] || '').trim() : '';
    if (raw) filename = raw;
  }
  const url = URL.createObjectURL(blob);
  const a = document.createElement('a');
  a.href = url;
  a.download = filename;
  document.body.appendChild(a);
  a.click();
  a.remove();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
