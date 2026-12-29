import React, { useEffect, useState, useSyncExternalStore } from 'react';
import EmployeePage from './pages/EmployeePage.jsx';
import QrPage from './pages/QrPage.jsx';
import KioskPage from './pages/KioskPage.jsx';
import GuardConsolePage from './pages/GuardConsolePage.jsx';
import AttendancePage from './pages/AttendancePage.jsx';
import ReportsPage from './pages/ReportsPage.jsx';
import AdministrationPage from './pages/AdministrationPage.jsx';
import LoginPage from './pages/LoginPage.jsx';
import DashboardView from './pages/DashboardView.jsx';
import { routes, canAccess, routeFromHash } from './navigation.js';
import { getSession, subscribeSession, getAccessToken } from './session.js';
import { logout, request, restoreSession } from './api.js';
import { createReportsApi } from './pages/reportsApi.js';
import RequestState from './components/RequestState.jsx';
import { centralStatusFromHealth } from './lib/deviceStatus.js';
import AppErrorBoundary from './components/AppErrorBoundary.jsx';
import { Button } from './components/ui/button.jsx';
import { Badge } from './components/ui/badge.jsx';
import { LayoutDashboard, QrCode, ScanLine, Users, Clock, FileText, Settings, Shield, LogIn, LogOut, Sun, Moon, ChevronLeft, ChevronRight, Menu, X } from 'lucide-react';

const API_BASE = import.meta.env?.VITE_API_BASE_URL ?? '/api/v1';

const reportsApi = createReportsApi(request, async (path, { signal } = {}) => {
  if (!/^\/(reports|audit)\/exports\/[0-9a-f-]+\/file$/.test(path)) throw new Error('Invalid export path');
  const headers = { 'X-Request-Id': crypto.randomUUID() };
  const token = getAccessToken();
  if (token) headers.Authorization = `Bearer ${token}`;
  const response = await fetch(API_BASE + path, {
    signal,
    credentials: 'same-origin',
    redirect: 'error',
    cache: 'no-store',
    headers,
  });
  if (!response.ok) throw new Error('Không tải được báo cáo: ' + response.status);
  return response.blob();
});

const components = {
  employees: EmployeePage,
  qr: QrPage,
  kiosk: KioskPage,
  guard: GuardConsolePage,
  attendance: AttendancePage,
  reports: ReportsPage,
  administration: AdministrationPage,
  login: LoginPage,
};

const MODULE_META = {
  employees: { kind: 'live', badge: 'Đã kết nối', desc: 'Quản lý hồ sơ nhân sự, tìm kiếm theo nhà máy và phân quyền.' },
  qr: { kind: 'live', badge: 'Đã kết nối', desc: 'Mã QR động ES256 hạn 60 giây để quét ra vào cổng.' },
  reports: { kind: 'live', badge: 'Đã kết nối', desc: 'Báo cáo chấm công, xuất CSV/XLSX/PDF, kỳ Payroll và kiểm toán.' },
  kiosk: { kind: 'live', badge: 'Camera tự động', desc: 'Màn hình quét QR tự động tại cổng, ghi nhận phiên IN/OUT tức thời.' },
  guard: { kind: 'edge', badge: 'Edge LAN', desc: 'Mở cổng thủ công / khẩn cấp có re-auth và theo dõi hiện diện.' },
  attendance: { kind: 'live', badge: 'Đã kết nối', desc: 'Bảng công ngày, sự kiện quẹt thẻ bất biến và điều chỉnh công.' },
  administration: { kind: 'live', badge: 'Đã kết nối', desc: 'Nhà máy, cổng turnstile, ca làm việc, cấu hình và DSR.' },
};

function NavIcon({ id }) {
  const props = { strokeWidth: 1.75, 'aria-hidden': 'true' };
  switch (id) {
    case 'home':
      return <LayoutDashboard {...props} />;
    case 'employees':
      return <Users {...props} />;
    case 'qr':
      return <QrCode {...props} />;
    case 'kiosk':
      return <ScanLine {...props} />;
    case 'guard':
      return <Shield {...props} />;
    case 'attendance':
      return <Clock {...props} />;
    case 'reports':
      return <FileText {...props} />;
    case 'administration':
      return <Settings {...props} />;
    default:
      return <LogIn {...props} />;
  }
}

function formatRemaining(expiresAt, now) {
  if (!expiresAt) return '';
  const sec = Math.max(0, Math.floor((Date.parse(expiresAt) - now) / 1000));
  const m = Math.floor(sec / 60);
  const s = String(sec % 60).padStart(2, '0');
  return `${m}:${s}`;
}

// PHỤ TRÁCH: Task 8. Hash routing hỗ trợ back/forward; các trang do chủ module triển khai.
export default function App() {
  const [hash, setHash] = useState(window.location.hash);
  const [logoutError, setLogoutError] = useState(null);
  const [loggingOut, setLoggingOut] = useState(false);
  const [restoring, setRestoring] = useState(() => !getSession());
  const [theme, setTheme] = useState(() => {
    try {
      return localStorage.getItem('tmc-theme') || 'dark';
    } catch { return 'dark'; }
  });

  useEffect(() => {
    document.documentElement.dataset.theme = theme;
    document.documentElement.style.colorScheme = theme;
    try { localStorage.setItem('tmc-theme', theme); } catch { /* bỏ qua nếu storage bị chặn */ }
  }, [theme]);

  useEffect(() => {
    if (getSession()) {
      setRestoring(false);
      return;
    }
    let active = true;
    restoreSession().finally(() => {
      if (active) setRestoring(false);
    });
    return () => { active = false; };
  }, []);
  const [now, setNow] = useState(() => Date.now());
  const [collapsed, setCollapsed] = useState(() => {
    try { return localStorage.getItem('tmc-sidebar') === 'collapsed'; } catch { return false; }
  });
  useEffect(() => {
    try { localStorage.setItem('tmc-sidebar', collapsed ? 'collapsed' : 'expanded'); } catch { /* bỏ qua */ }
  }, [collapsed]);
  // Mobile (<=900px): sidebar là drawer trượt, đóng mặc định.
  const [mobileNav, setMobileNav] = useState(false);
  useEffect(() => { setMobileNav(false); }, [hash]);
  useEffect(() => {
    if (!mobileNav) return undefined;
    const onKey = (event) => { if (event.key === 'Escape') setMobileNav(false); };
    document.addEventListener('keydown', onKey);
    const prevOverflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    return () => {
      document.removeEventListener('keydown', onKey);
      document.body.style.overflow = prevOverflow;
    };
  }, [mobileNav]);
  const session = useSyncExternalStore(subscribeSession, getSession, () => null);
  const [centralStatus, setCentralStatus] = useState('UNKNOWN');

  // Header không suy diễn ONLINE từ phiên đăng nhập: chỉ health thật của
  // Central (UP) mới ONLINE, lỗi/không rõ hiện UNKNOWN, DOWN hiện OFFLINE.
  useEffect(() => {
    if (!session) { setCentralStatus('UNKNOWN'); return undefined; }
    let active = true;
    const check = async () => {
      try {
        const response = await fetch('/actuator/health', { cache: 'no-store', credentials: 'same-origin' });
        const body = await response.json().catch(() => null);
        if (active) setCentralStatus(centralStatusFromHealth(response.ok, body));
      } catch {
        if (active) setCentralStatus('UNKNOWN');
      }
    };
    check();
    const timer = setInterval(check, 30_000);
    return () => { active = false; clearInterval(timer); };
  }, [session?.actor?.userId]);
  const route = routeFromHash(hash);

  useEffect(() => {
    const changed = () => { setHash(window.location.hash); setLogoutError(null); };
    window.addEventListener('hashchange', changed);
    return () => window.removeEventListener('hashchange', changed);
  }, []);

  useEffect(() => {
    if (!session) return undefined;
    const timer = setInterval(() => setNow(Date.now()), 1000);
    return () => clearInterval(timer);
  }, [session]);

  useEffect(() => {
    document.title = `${route?.title || 'Không tìm thấy'} · TMC`;
  }, [route]);

  // Đã đăng nhập mà vào #/login thì chuyển thẳng về Tổng quan.
  useEffect(() => {
    if (session && route?.id === 'login') window.location.hash = '/home';
  }, [session, route?.id]);

  const ActivePage = route && components[route.id];
  const showStandaloneLogin = !session && route?.id !== 'kiosk';

  if (session && route?.id === 'login') {
    return (
      <main id="content" className="login-standalone" tabIndex={-1}>
        <div className="ops-empty session-restoring" aria-busy="true">
          <p>Đã đăng nhập — đang chuyển về Tổng quan…</p>
        </div>
      </main>
    );
  }

  async function signOut() {
    setLoggingOut(true);
    setLogoutError(null);
    try {
      await logout();
      window.location.hash = '/login';
    } catch (error) {
      setLogoutError(error);
    } finally {
      setLoggingOut(false);
    }
  }

  if (restoring && !session && route?.id !== 'kiosk') {
    return (
      <main id="content" className="login-standalone" tabIndex={-1}>
        <div className="ops-empty session-restoring" aria-busy="true">
          <img src="/brand/tmc-mark.svg" alt="" width="44" height="44" />
          <span className="session-spinner" aria-hidden="true" />
          <p>Đang khôi phục phiên làm việc…</p>
        </div>
      </main>
    );
  }

  if (showStandaloneLogin) {
    return (
      <main id="content" className="login-standalone" tabIndex={-1}>
        <AppErrorBoundary key="login:guest">
          <LoginPage
            onLoginSuccess={() => {
              const current = routeFromHash(window.location.hash);
              if (!current || current.id === 'login') {
                window.location.hash = '/home';
              }
            }}
          />
        </AppErrorBoundary>
      </main>
    );
  }

  return (
    <div className={`layout${collapsed ? ' layout--collapsed' : ''}${mobileNav ? ' layout--mobile-open' : ''}`}>
      <a
        className="skip-link"
        href="#content"
        onClick={(event) => {
          event.preventDefault();
          document.getElementById('content')?.focus();
        }}
      >
        Đến nội dung chính
      </a>

      <button
        type="button"
        className="mobile-nav-backdrop"
        aria-label="Đóng thanh điều hướng"
        tabIndex={mobileNav ? 0 : -1}
        onClick={() => setMobileNav(false)}
      />

      <aside className="sidebar" id="tmc-sidebar">
        <a className="brand" href="#/home">
          <img
            src="/brand/tmc-mark.svg"
            alt=""
            className="brand-logo-mark"
            width="36"
            height="36"
          />
          <span className="brand-text">
            <strong>TMC System</strong>
            <span>Kiểm soát cổng &amp; Chấm công</span>
          </span>
        </a>
        <Button
          type="button"
          variant="ghost"
          className="sidebar-collapse"
          onClick={() => setCollapsed(!collapsed)}
          aria-label={collapsed ? 'Mở rộng thanh điều hướng' : 'Thu gọn thanh điều hướng'}
          title={collapsed ? 'Mở rộng' : 'Thu gọn'}
        >
          {collapsed ? <ChevronRight strokeWidth={2} aria-hidden="true" /> : <ChevronLeft strokeWidth={2} aria-hidden="true" />}
        </Button>

        <nav aria-label="Các chức năng">
          {[
            { label: 'Vận hành', ids: ['home', 'kiosk', 'guard', 'qr'] },
            { label: 'Dữ liệu', ids: ['employees', 'attendance', 'reports'] },
            { label: 'Hệ thống', ids: ['administration', 'login'] },
          ].map((group) => {
            const items = routes.filter(
              (item) => group.ids.includes(item.id)
                && (item.id !== 'login' || !session)
                && canAccess(item, session),
            );
            if (!items.length) return null;
            return (
              <div className="nav-group" key={group.label}>
                <p className="sidebar-section-label" aria-hidden="true">{group.label}</p>
                {items.map((item) => (
                  <a
                    key={item.id}
                    href={`#/${item.id}`}
                    aria-current={route?.id === item.id ? 'page' : undefined}
                    title={item.title}
                    onClick={() => setMobileNav(false)}
                  >
                    <NavIcon id={item.id} />
                    <span>{item.title}</span>
                  </a>
                ))}
              </div>
            );
          })}
        </nav>

        <div className="session">
          <div className="session-meta">
            <span className={`session-dot${session ? ' session-dot--online' : ''}`}>
              {session ? 'Đang hoạt động' : 'Chưa đăng nhập'}
            </span>
            {session && (
              <span className="session-timer" title="Thời gian còn lại của phiên">
                {formatRemaining(session.expiresAt, now)}
              </span>
            )}
          </div>
          {session ? (
            <Button variant="outline" onClick={signOut} disabled={loggingOut}>
              <LogOut size={16} aria-hidden="true" />
              {loggingOut ? 'Đang đăng xuất…' : 'Đăng xuất'}
            </Button>
          ) : (
            <Button variant="outline" onClick={() => { window.location.hash = '/login'; }}>
              <LogIn size={16} aria-hidden="true" />
              Đăng nhập
            </Button>
          )}
        </div>
      </aside>

      <main id="content" tabIndex={-1}>
        <header className="topbar">
          <button
            type="button"
            className="mobile-menu-btn"
            aria-label={mobileNav ? 'Đóng thanh điều hướng' : 'Mở thanh điều hướng'}
            aria-expanded={mobileNav}
            aria-controls="tmc-sidebar"
            onClick={() => setMobileNav(!mobileNav)}
          >
            {mobileNav ? <X strokeWidth={2} aria-hidden="true" /> : <Menu strokeWidth={2} aria-hidden="true" />}
          </button>
          <div className="topbar-title">
            <span className="breadcrumb-root">TMC</span>
            <span className="breadcrumb-sep" aria-hidden="true">/</span>
            <h1>{route?.title || 'Không tìm thấy trang'}</h1>
            <span className="topbar-live-dot" aria-hidden="true" title={centralStatus === 'ONLINE' ? 'Central đang hoạt động' : 'Chưa xác nhận được trạng thái Central'} />
            <Badge variant={!session ? 'secondary' : centralStatus === 'ONLINE' ? 'signal' : centralStatus === 'OFFLINE' ? 'destructive' : 'warning'} className={`ops-status ops-status--${!session ? 'guest' : centralStatus.toLowerCase()}`}>
              {!session ? 'GUEST MODE' : centralStatus === 'ONLINE' ? 'CENTRAL ONLINE' : centralStatus === 'OFFLINE' ? 'CENTRAL OFFLINE' : 'CENTRAL KHÔNG RÕ'}
            </Badge>
          </div>
          <div className="ops-clock" aria-label="Đồng hồ hệ thống">
            <span className="ops-clock-time">{new Date(now).toLocaleTimeString('vi-VN', { hour12: false })}</span>
            <span className="ops-clock-date">{new Date(now).toLocaleDateString('vi-VN', { weekday: 'short', day: '2-digit', month: '2-digit', year: 'numeric' })}</span>
          </div>
          <div className="topbar-actions">
            <Button
              type="button"
              variant="ghost"
              className="theme-toggle"
              onClick={() => setTheme(theme === 'dark' ? 'light' : 'dark')}
              aria-label={theme === 'dark' ? 'Chuyển sang giao diện sáng' : 'Chuyển sang giao diện tối'}
              title={theme === 'dark' ? 'Giao diện sáng' : 'Giao diện tối'}
            >
              {theme === 'dark' ? (
                <Sun strokeWidth={1.8} aria-hidden="true" />
              ) : (
                <Moon strokeWidth={1.8} aria-hidden="true" />
              )}
              <span>{theme === 'dark' ? 'Sáng' : 'Tối'}</span>
            </Button>
          <div className="account-badge">
            <span className="avatar">{session ? (session.actor.roles?.[0]?.slice(0, 2) || 'TV') : 'KH'}</span>
            <div>
              <strong>{session ? `Phạm vi: ${session.actor.scope}` : 'Khách'}</strong>
              <small>{session ? session.actor.roles.join(' · ') : 'Chưa đăng nhập'}</small>
            </div>
          </div>
          </div>
        </header>

        <div className="main-body">
          {logoutError && <RequestState error={logoutError} />}

          {!route ? (
            <section className="state-card">
              <h2>Không tìm thấy trang</h2>
              <p>Đường dẫn bạn truy cập không tồn tại trong hệ thống.</p>
              <a className="primary-link" href="#/home">Về tổng quan</a>
            </section>
          ) : route.id === 'home' ? (
            <DashboardView
              session={session}
              moduleMeta={MODULE_META}
              renderIcon={(id) => <NavIcon id={id} />}
            />
          ) : !canAccess(route, session) ? (
            <section className="state-card">
              <h2>{route.title}</h2>
              <p role="status">
                {session
                  ? 'Phiên hiện tại chưa có quyền truy cập chức năng này.'
                  : 'Bạn cần đăng nhập để truy cập chức năng này.'}
              </p>
              {!session && (
                <a className="primary-link" href="#/login">Đến trang đăng nhập →</a>
              )}
            </section>
          ) : (
            <AppErrorBoundary key={`${route.id}:${session?.actor.userId || 'guest'}`}>
              <div className={`workspace-page page-${route.id}`}>
                <ActivePage session={session} actor={session?.actor} api={reportsApi} />
              </div>
            </AppErrorBoundary>
          )}
        </div>
      </main>
    </div>
  );
}
