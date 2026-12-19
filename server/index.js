'use strict';

/**
 * 모노드피 전용 리눅스 서버
 *
 * Oracle Cloud 무료 VM 같은 개인 리눅스 서버에서 실행되며,
 * Playwright Chromium 브라우저를 HTTP API로 조종할 수 있게 해줍니다.
 *
 * 인증: Authorization: Bearer <MONO_TOKEN>
 * 환경변수:
 *   MONO_TOKEN       (필수) API 토큰
 *   PORT             (기본 8787)
 *   HOST             (기본 127.0.0.1 — 로컬만 수신. 외부에 열려면 HTTPS 역프록시 뒤에서만 쓰세요)
 *   TRUST_PROXY      (1이면 X-Forwarded-* 헤더를 신뢰, 역프록시 뒤에서 사용)
 *   HEADLESS         (기본 1, 0이면 화면 표시)
 *   ALLOW_PRIVATE    (1이면 localhost/사설 IP 접속 허용, 기본 차단)
 *   MONO_NO_SANDBOX  (1이면 Chromium --no-sandbox 로 실행. 꼭 필요한 컨테이너/root 환경에서만)
 *
 * 보안: 기본 바인딩이 127.0.0.1 이므로 같은 기기에서만 접속할 수 있습니다.
 * 원격의 앱에서 쓰려면 Caddy/Nginx 같은 역프록시로 HTTPS(TLS)를 붙이고
 * 방화벽에서 8787 포트를 외부에 직접 열지 마세요. (HOST=0.0.0.0 직접 노출 비추천)
 */

const http = require('node:http');
const crypto = require('node:crypto');
const dns = require('node:dns').promises;
const net = require('node:net');
const { chromium } = require('playwright');

const PORT = Number(process.env.PORT || 8787);
const HOST = process.env.HOST || '127.0.0.1';
const TOKEN = process.env.MONO_TOKEN || '';
const HEADLESS = process.env.HEADLESS !== '0';
const ALLOW_PRIVATE = process.env.ALLOW_PRIVATE === '1';
const USE_NO_SANDBOX = process.env.MONO_NO_SANDBOX === '1';
const TRUST_PROXY = process.env.TRUST_PROXY === '1';
const MAX_BODY_BYTES = 1024 * 1024;
const ALLOWED_PORTS = new Set(['', '80', '443', '8080', '8443']);

if (!TOKEN) {
  console.error('[mono] MONO_TOKEN 환경변수가 필요합니다. 예: MONO_TOKEN=$(openssl rand -hex 32) node index.js');
  process.exit(1);
}

let browser = null;
let context = null;
let page = null;
let launching = null;

// 브라우저 조작은 한 번에 하나씩 순서대로 실행합니다.
let queue = Promise.resolve();
function enqueue(task) {
  const run = queue.then(task, task);
  queue = run.catch(() => {});
  return run;
}

async function ensurePage() {
  if (page && !page.isClosed()) return page;
  if (!launching) {
    launching = (async () => {
      browser = await chromium.launch({
        headless: HEADLESS,
        // --no-sandbox 는 컨테이너/root 처럼 샌드박스를 못 쓰는 환경에서만 MONO_NO_SANDBOX=1 로 켠다.
        args: [...(USE_NO_SANDBOX ? ['--no-sandbox'] : []), '--disable-dev-shm-usage', '--disable-gpu'],
      });
      context = await browser.newContext({
        viewport: { width: 1280, height: 800 },
        locale: 'ko-KR',
        timezoneId: 'Asia/Seoul',
        userAgent:
          'Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36 MonoDepiy/1.0',
      });
      if (!ALLOW_PRIVATE) {
        // 리디렉트·서브리소스로 사설망/메타데이터 주소에 닿는 것도 막는다 (호스트별 결과 캐시)
        const hostCache = new Map();
        const isBlockedHost = async (host) => {
          if (host === 'localhost' || host.endsWith('.local') || host.endsWith('.internal')) return true;
          if (net.isIP(host)) return isPrivateIp(host);
          const c = hostCache.get(host);
          if (c && Date.now() - c.at < 60000) return c.blocked;
          let blocked = false;
          try {
            const recs = await dns.lookup(host, { all: true });
            blocked = recs.some((r) => isPrivateIp(r.address));
          } catch { blocked = false; }
          hostCache.set(host, { blocked, at: Date.now() });
          return blocked;
        };
        await context.route('**/*', async (route) => {
          try {
            const reqUrl = new URL(route.request().url());
            if (reqUrl.protocol !== 'http:' && reqUrl.protocol !== 'https:') return route.continue();
            if (await isBlockedHost(reqUrl.hostname.toLowerCase())) return route.abort('blockedbyclient');
            return route.continue();
          } catch {
            return route.continue();
          }
        });
      }
      page = await context.newPage();
      page.setDefaultTimeout(15000);
      page.setDefaultNavigationTimeout(45000);
      return page;
    })().finally(() => {
      launching = null;
    });
  }
  return launching;
}

function isPrivateIp(ip) {
  if (net.isIPv4(ip)) {
    const [a, b] = ip.split('.').map(Number);
    return (
      a === 10 ||
      a === 127 ||
      a === 0 ||
      (a === 172 && b >= 16 && b <= 31) ||
      (a === 192 && b === 168) ||
      (a === 169 && b === 254) ||
      (a === 100 && b >= 64 && b <= 127)
    );
  }
  if (net.isIPv6(ip)) {
    const lower = ip.toLowerCase();
    return (
      lower === '::1' ||
      lower.startsWith('fe80:') ||
      lower.startsWith('fc') ||
      lower.startsWith('fd') ||
      lower.startsWith('::ffff:127.') ||
      lower.startsWith('::ffff:10.') ||
      lower.startsWith('::ffff:192.168.')
    );
  }
  return false;
}

async function validateUrl(raw) {
  let url;
  try {
    url = new URL(raw);
  } catch {
    throw httpError(400, '올바른 URL이 아니에요.');
  }
  if (!['http:', 'https:'].includes(url.protocol)) {
    throw httpError(400, 'http/https 주소만 열 수 있어요.');
  }
  if (url.username || url.password) {
    throw httpError(400, '주소에 아이디/비밀번호를 넣을 수 없어요.');
  }
  if (!ALLOWED_PORTS.has(url.port)) {
    throw httpError(403, `이 포트로는 열 수 없어요: ${url.port}`);
  }
  if (!ALLOW_PRIVATE) {
    const host = url.hostname.toLowerCase();
    if (host === 'localhost' || host.endsWith('.local') || host.endsWith('.internal')) {
      throw httpError(403, '로컬/내부 주소는 차단돼 있어요. 필요하면 ALLOW_PRIVATE=1로 실행하세요.');
    }
    if (net.isIP(host)) {
      if (isPrivateIp(host)) throw httpError(403, '사설 IP 주소는 차단돼 있어요.');
    } else {
      // DNS rebinding으로 클라우드 메타데이터(169.254.169.254 등)에 닿는 것을 막습니다.
      try {
        const records = await dns.lookup(host, { all: true });
        if (records.some((r) => isPrivateIp(r.address))) {
          throw httpError(403, '내부 IP로 해석되는 주소는 차단돼 있어요.');
        }
      } catch (err) {
        if (err.status) throw err;
        throw httpError(400, `주소를 찾을 수 없어요: ${host}`);
      }
    }
  }
  return url.toString();
}

function httpError(status, message) {
  const err = new Error(message);
  err.status = status;
  return err;
}

function sendJson(res, status, data) {
  const body = JSON.stringify(data);
  res.writeHead(status, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': Buffer.byteLength(body),
    'Access-Control-Allow-Origin': '*',
    'Access-Control-Allow-Headers': 'authorization, content-type',
    'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
  });
  res.end(body);
}

function authorized(req) {
  const header = req.headers.authorization || '';
  const match = /^Bearer\s+(.+)$/i.exec(header);
  if (!match) return false;
  const given = Buffer.from(match[1].trim());
  const expected = Buffer.from(TOKEN);
  return given.length === expected.length && crypto.timingSafeEqual(given, expected);
}

function readBody(req) {
  return new Promise((resolve, reject) => {
    const chunks = [];
    let size = 0;
    req.on('data', (chunk) => {
      size += chunk.length;
      if (size > MAX_BODY_BYTES) {
        reject(httpError(413, '요청이 너무 커요.'));
        req.destroy();
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => {
      const text = Buffer.concat(chunks).toString('utf8');
      if (!text) return resolve({});
      try {
        resolve(JSON.parse(text));
      } catch {
        reject(httpError(400, 'JSON 형식이 아니에요.'));
      }
    });
    req.on('error', reject);
  });
}

async function pageState(p) {
  return {
    ok: true,
    url: p.url(),
    title: await p.title().catch(() => ''),
  };
}

async function findLocator(p, body) {
  if (body.selector) return p.locator(body.selector).first();
  if (body.text) {
    // 버튼/링크를 먼저 찾고, 없으면 텍스트가 있는 요소를 찾습니다.
    const byRole = p
      .getByRole('button', { name: body.text })
      .or(p.getByRole('link', { name: body.text }))
      .first();
    if (await byRole.count().catch(() => 0)) return byRole;
    return p.getByText(body.text, { exact: false }).first();
  }
  return null;
}

const handlers = {
  'POST /browser/open': async (body) => {
    const raw = body.url || body.href;
    if (!raw) throw httpError(400, 'url이 필요해요.');
    const url = await validateUrl(/^[a-z][a-z0-9+.-]*:/i.test(raw) ? raw : `https://${raw}`);
    const p = await ensurePage();
    await p.goto(url, { waitUntil: 'domcontentloaded' });
    await p.waitForLoadState('networkidle', { timeout: 5000 }).catch(() => {});
    return pageState(p);
  },

  'POST /browser/click': async (body) => {
    const p = await ensurePage();
    if (typeof body.x === 'number' && typeof body.y === 'number') {
      await p.mouse.click(body.x, body.y);
    } else {
      const locator = await findLocator(p, body);
      if (!locator) throw httpError(400, 'selector, text, 또는 x/y 좌표가 필요해요.');
      await locator.scrollIntoViewIfNeeded({ timeout: 5000 }).catch(() => {});
      await locator.click({ timeout: 10000 });
    }
    await p.waitForLoadState('domcontentloaded', { timeout: 5000 }).catch(() => {});
    return pageState(p);
  },

  'POST /browser/type': async (body) => {
    const value = body.value ?? body.text ?? body.input;
    if (value === undefined) throw httpError(400, 'value(입력할 글자)가 필요해요.');
    const p = await ensurePage();
    let locator = null;
    if (body.selector) locator = p.locator(body.selector).first();
    else if (body.placeholder) locator = p.getByPlaceholder(body.placeholder).first();
    else if (body.label) locator = p.getByLabel(body.label).first();
    else {
      locator = p
        .locator('input:not([type="hidden"]):not([type="submit"]):not([type="button"]), textarea, [contenteditable="true"]')
        .first();
    }
    await locator.scrollIntoViewIfNeeded({ timeout: 5000 }).catch(() => {});
    await locator.click({ timeout: 10000 });
    if (body.clear !== false) {
      await locator.fill(String(value)).catch(async () => {
        await p.keyboard.press('Control+A');
        await p.keyboard.type(String(value));
      });
    } else {
      await p.keyboard.type(String(value));
    }
    if (body.submit) {
      await p.keyboard.press('Enter');
      await p.waitForLoadState('domcontentloaded', { timeout: 8000 }).catch(() => {});
    }
    return pageState(p);
  },

  'POST /browser/scroll': async (body) => {
    const p = await ensurePage();
    if (body.selector || body.text) {
      const locator = await findLocator(p, body);
      if (locator) await locator.scrollIntoViewIfNeeded({ timeout: 8000 });
    } else if (body.to === 'top') {
      await p.evaluate(() => window.scrollTo(0, 0));
    } else if (body.to === 'bottom') {
      await p.evaluate(() => window.scrollTo(0, document.body.scrollHeight));
    } else {
      const dy = typeof body.dy === 'number' ? body.dy : typeof body.y === 'number' ? body.y : 600;
      const dx = typeof body.dx === 'number' ? body.dx : typeof body.x === 'number' ? body.x : 0;
      await p.mouse.wheel(dx, dy);
    }
    await p.waitForTimeout(300);
    return pageState(p);
  },

  'POST /browser/read': async (body) => {
    const p = await ensurePage();
    const maxChars = Math.min(Math.max(Number(body.maxChars) || 8000, 100), 50000);
    const data = await p.evaluate((limit) => {
      const text = (document.body?.innerText || '').replace(/\n{3,}/g, '\n\n').trim();
      const links = Array.from(document.querySelectorAll('a[href]'))
        .slice(0, 50)
        .map((a) => ({ text: (a.innerText || a.textContent || '').trim().slice(0, 120), href: a.href }))
        .filter((l) => l.href && !l.href.startsWith('javascript:'));
      const inputs = Array.from(
        document.querySelectorAll('input:not([type="hidden"]), textarea, select')
      )
        .slice(0, 30)
        .map((el) => ({
          tag: el.tagName.toLowerCase(),
          type: el.getAttribute('type') || '',
          name: el.getAttribute('name') || '',
          placeholder: el.getAttribute('placeholder') || '',
          label: el.getAttribute('aria-label') || '',
        }));
      return { text: text.slice(0, limit), links, inputs };
    }, maxChars);
    return { ...(await pageState(p)), ...data };
  },

  'POST /browser/back': async () => {
    const p = await ensurePage();
    await p.goBack({ waitUntil: 'domcontentloaded' }).catch(() => {});
    return pageState(p);
  },

  'POST /browser/forward': async () => {
    const p = await ensurePage();
    await p.goForward({ waitUntil: 'domcontentloaded' }).catch(() => {});
    return pageState(p);
  },

  'POST /browser/reload': async () => {
    const p = await ensurePage();
    await p.reload({ waitUntil: 'domcontentloaded' });
    return pageState(p);
  },
};

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, `http://${req.headers.host || 'localhost'}`);
  const route = `${req.method} ${url.pathname}`;

  if (req.method === 'OPTIONS') {
    res.writeHead(204, {
      'Access-Control-Allow-Origin': '*',
      'Access-Control-Allow-Headers': 'authorization, content-type',
      'Access-Control-Allow-Methods': 'GET, POST, OPTIONS',
      'Access-Control-Max-Age': '86400',
    });
    return res.end();
  }

  if (route === 'GET /health') {
    return sendJson(res, 200, {
      ok: true,
      service: 'mono-depiy-server',
      browserReady: Boolean(page && !page.isClosed()),
      time: new Date().toISOString(),
    });
  }

  if (!authorized(req)) {
    return sendJson(res, 401, { ok: false, error: '토큰이 없거나 틀렸어요.' });
  }

  try {
    if (route === 'GET /browser/screenshot') {
      const buffer = await enqueue(async () => {
        const p = await ensurePage();
        return p.screenshot({ type: 'png', fullPage: url.searchParams.get('full') === '1' });
      });
      if (url.searchParams.get('format') === 'json') {
        return sendJson(res, 200, { ok: true, image: `data:image/png;base64,${buffer.toString('base64')}` });
      }
      res.writeHead(200, {
        'Content-Type': 'image/png',
        'Content-Length': buffer.length,
        'Access-Control-Allow-Origin': '*',
      });
      return res.end(buffer);
    }

    const handler = handlers[route];
    if (!handler) return sendJson(res, 404, { ok: false, error: `없는 경로예요: ${route}` });

    const body = req.method === 'POST' ? await readBody(req) : {};
    const result = await enqueue(() => handler(body));
    return sendJson(res, 200, result);
  } catch (err) {
    const status = err.status || 500;
    if (status >= 500) console.error('[mono]', route, err);
    return sendJson(res, status, { ok: false, error: err.message || '서버 오류예요.' });
  }
});

server.listen(PORT, HOST, () => {
  console.log(`[mono] 모노드피 서버 실행 중: http://${HOST}:${PORT}`);
  console.log('[mono] 상태 확인: GET /health');
  if (HOST === '0.0.0.0' || HOST === '::') {
    console.warn('[mono] 경고: 0.0.0.0 바인딩은 외부에 직접 노출됩니다. HTTPS 역프록시(Caddy/Nginx) 뒤에 두고 방화벽으로 막으세요.');
  } else {
    console.log('[mono] 이 기기(127.0.0.1)에서만 수신합니다. 원격에서 쓰려면 HTTPS 역프록시(Caddy/Nginx) + 방화벽 뒤에 두세요. TRUST_PROXY=1 로 프록시 헤더를 신뢰할 수 있습니다.');
  }
});

async function shutdown() {
  console.log('[mono] 종료 중...');
  server.close();
  if (browser) await browser.close().catch(() => {});
  process.exit(0);
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);
